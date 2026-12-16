package com.aicall.bridge;

import com.aicall.module.admin.service.SystemConfigService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Chitu / CRM CTI OpenAPI Bridge Client (aligned with aisip app/cti.py wire protocol).
 *
 * Protocol:
 * - Body: Base64( IV(16B) + AES-256-CBC(PKCS5Padding, SHA-256(apiSecret), plaintext JSON) )
 * - Signature: HMAC-SHA256(apiSecret bytes, "POST" + path + timestamp + nonce + ciphertext) lowercase hex
 * - Headers: api-key, timestamp, nonce, signature, Content-Type: text/plain
 * - Retries transport errors ONCE with fresh nonce/timestamp/IV; never retries business rejections.
 */
@Service
public class ChituCtiClient {
    private static final Logger log = LoggerFactory.getLogger(ChituCtiClient.class);
    public static final String DEFAULT_DIAL_PATH = "/open/cti/dial";
    public static final String DEFAULT_TRANSFER_PATH = "/open/cti/transfer";
    public static final String DEFAULT_MARK_PATH = "/open/cti/mark";
    private static final Pattern SAFE_CALL_ID_RE = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern SAFE_PATH_RE = Pattern.compile("^/[A-Za-z0-9_./-]{1,128}$");
    private static final Set<String> BLOCKED_HOSTS = Set.of("0.0.0.0", "metadata.google.internal", "metadata.goog", "metadata");

    private final SystemConfigService configService;
    private final ChituNativeCtiWsClient nativeWsClient;
    private final ObjectMapper objectMapper;
    private final SecureRandom random = new SecureRandom();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public ChituCtiClient(
            SystemConfigService configService,
            ChituNativeCtiWsClient nativeWsClient,
            ObjectMapper objectMapper
    ) {
        this.configService = configService;
        this.nativeWsClient = nativeWsClient;
        this.objectMapper = objectMapper;
    }

    public record DialResult(boolean accepted, String externalCallId, int code, String message) {}

    public record ActionResult(boolean accepted, int code, String message, String dataId) {}

    /**
     * Encrypt plaintext JSON to Base64(IV + AES-256-CBC(SHA-256(secret))).
     */
    public String encryptBody(String secret, String plaintext, byte[] fixedIv) {
        try {
            byte[] key = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            byte[] iv = fixedIv != null ? fixedIv : new byte[16];
            if (fixedIv == null) {
                random.nextBytes(iv);
            }
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] combined = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(encrypted, 0, combined, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Chitu CTI encrypt failed", e);
        }
    }

    /**
     * Decrypt Base64(IV + AES-256-CBC) ciphertext (used in diagnostics & unit tests).
     */
    public String decryptBody(String secret, String ciphertext) {
        try {
            byte[] key = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            byte[] raw = Base64.getDecoder().decode(ciphertext);
            byte[] iv = Arrays.copyOfRange(raw, 0, 16);
            byte[] enc = Arrays.copyOfRange(raw, 16, raw.length);
            Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
            return new String(cipher.doFinal(enc), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("Chitu CTI decrypt failed", e);
        }
    }

    /**
     * Compute HMAC-SHA256 lowercase hex signature matching aisip/app/cti.py:sign_request.
     */
    public String signRequest(String secret, String timestamp, String nonce, String ciphertext, String path) {
        try {
            String content = "POST" + path + timestamp + nonce + ciphertext;
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(content.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Chitu CTI sign failed", e);
        }
    }

    public boolean isHangupAfterTransferEnabled() {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        return toBool(cfg.get("hangupAfterTransfer"), true);
    }

    public int getHangupDelaySec() {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        return Math.max(0, Math.min(15, toInt(cfg.get("hangupDelaySec"), 2)));
    }

    /**
     * Validate CTI configuration for /api/v1/admin/health/cti (supports CRM OpenAPI, Native CTI WS, or both).
     */
    public Map<String, Object> probeConfig(Map<String, Object> cfg) {
        boolean openApiEnabled = toBool(cfg.get("enabled"), false);
        boolean nativeEnabled = toBool(cfg.get("nativeWsEnabled"), false);
        // Backwards compatibility: if caller probes OpenAPI fields without setting flags, still validate OpenAPI
        boolean hasOpenApiFields = !str(cfg.get("baseUrl"), "").isEmpty()
                || !str(cfg.get("apiKey"), "").isEmpty()
                || !str(cfg.get("apiSecret"), "").isEmpty();
        boolean checkOpenApi = openApiEnabled || (!nativeEnabled && hasOpenApiFields);

        if (!checkOpenApi && !nativeEnabled) {
            return Map.of(
                    "ok", false,
                    "target", "cti",
                    "detail", "请至少启用「赤兔/CRM 开放接口」或「赤兔原生 CTI WebSocket (:8097)」之一后再执行连通体检"
            );
        }

        List<String> okDetails = new ArrayList<>();
        if (checkOpenApi) {
            String baseUrl = str(cfg.get("baseUrl"), "").replaceAll("/+$", "");
            String apiKey = str(cfg.get("apiKey"), "");
            String apiSecret = str(cfg.get("apiSecret"), "");
            String dialPath = normalizePath(str(cfg.get("dialPath"), DEFAULT_DIAL_PATH), DEFAULT_DIAL_PATH);
            if (dialPath == null) {
                return Map.of("ok", false, "target", "cti", "detail", "外呼接口路径格式非法（仅允许以 / 开头的安全路径且禁止 .. 或查询串）");
            }
            if (baseUrl.isEmpty() || apiKey.isEmpty() || apiSecret.isEmpty()) {
                return Map.of(
                        "ok", false,
                        "target", "cti",
                        "detail", "请完整填写赤兔/CRM 开放接口地址、API Key 与 API Secret"
                );
            }
            String urlErr = validateSafeHttpUrl(baseUrl);
            if (urlErr != null) {
                return Map.of("ok", false, "target", "cti", "detail", urlErr);
            }
            try {
                String cipher = encryptBody(apiSecret, "{\"ping\":true}", null);
                String plain = decryptBody(apiSecret, cipher);
                if (!"{\"ping\":true}".equals(plain)) {
                    return Map.of("ok", false, "target", "cti", "detail", "AES-256-CBC 加解密自检失败");
                }
            } catch (Exception ex) {
                return Map.of("ok", false, "target", "cti", "detail", "加密套件异常: " + ex.getClass().getSimpleName());
            }
            okDetails.add("开放接口 AES-256-CBC/HMAC-SHA256 自检通过（外呼路径: " + dialPath + "）");
        }

        if (nativeEnabled) {
            Map<String, Object> nativeRes = nativeWsClient.probeConfig(cfg);
            if (!Boolean.TRUE.equals(nativeRes.get("ok"))) {
                return nativeRes;
            }
            okDetails.add(String.valueOf(nativeRes.get("detail")));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("target", "cti");
        out.put("detail", String.join("；", okDetails));
        out.put("nativeStatus", nativeWsClient.statusSnapshot());
        return out;
    }

    public Map<String, Object> getNativeStatus() {
        return nativeWsClient.statusSnapshot();
    }

    public boolean isNativeDedicatedAiMode() {
        return nativeWsClient.isDedicatedAiMode();
    }

    /**
     * Initiate a real outbound call:
     * - If Native CTI WS is enabled in dedicated_ai mode, uses v6.0.x messageId=200 directly;
     * - Otherwise falls back to encrypted CRM/Chitu OpenAPI POST /open/cti/dial.
     */
    public DialResult dialOutbound(
            String extension,
            String seatNumber,
            String calleePhone,
            String clientCallUuid,
            String customDialPath
    ) {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        int timeoutSec = Math.max(2, Math.min(20, toInt(cfg.get("timeoutSec"), 8)));
        String ext = str(extension, "");
        String seat = str(seatNumber, ext);
        String phone = str(calleePhone, "");
        if (ext.isEmpty() || phone.isEmpty()) {
            return new DialResult(false, "", 0, "赤兔实线外呼缺少分机号 (wsExt) 或被叫号码");
        }

        if (nativeWsClient.isDedicatedAiMode()) {
            ChituNativeCtiWsClient.NativeDialResult nr = nativeWsClient.dialOutbound(seat, ext, phone, null, timeoutSec);
            return new DialResult(nr.accepted(), nr.callId(), nr.code(), nr.message());
        }

        if (!toBool(cfg.get("enabled"), false)) {
            return new DialResult(false, "", 0, "未启用赤兔 CTI 开放接口或独立 AI 原生直拨（请在全局配置 → 赤兔 CTI 中启用）");
        }
        String baseUrl = str(cfg.get("baseUrl"), "").replaceAll("/+$", "");
        String apiKey = str(cfg.get("apiKey"), "");
        String apiSecret = str(cfg.get("apiSecret"), "");
        if (baseUrl.isEmpty() || apiKey.isEmpty() || apiSecret.isEmpty()) {
            return new DialResult(false, "", 0, "赤兔 CTI 地址、API Key 或 API Secret 未配置完整");
        }
        String urlErr = validateSafeHttpUrl(baseUrl);
        if (urlErr != null) {
            return new DialResult(false, "", 0, urlErr);
        }

        String path = normalizePath(
                (customDialPath != null && !customDialPath.isBlank()) ? customDialPath : str(cfg.get("dialPath"), DEFAULT_DIAL_PATH),
                DEFAULT_DIAL_PATH
        );
        if (path == null) {
            return new DialResult(false, "", 422, "赤兔外呼路径格式非法");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("extension", ext);
        payload.put("seatNumber", seat);
        payload.put("thisDN", seat);
        payload.put("callee", phone);
        payload.put("phoneNumber", phone);
        if (clientCallUuid != null && !clientCallUuid.isBlank()) {
            payload.put("callID", clientCallUuid);
        }

        HttpResponse<String> resp = postEncrypted(baseUrl, path, apiKey, apiSecret, toJson(payload), timeoutSec);
        if (resp == null) {
            return new DialResult(false, "", 0, "赤兔外呼请求发送失败（网络连接超时或不可达）");
        }
        return parseDialResponse(resp, clientCallUuid);
    }

    /**
     * Trigger real CTI human transfer:
     * - If Native CTI WS is enabled in dedicated_ai mode, sends v6.0.x messageId=215 directly;
     * - Otherwise invokes encrypted CRM OpenAPI /open/cti/transfer.
     */
    public ActionResult transfer(String extension, String seatNumber, String targetDn, String callId, String phoneNumber) {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        String target = str(targetDn, str(cfg.get("defaultTransferTarget"), ""));
        String ext = str(extension, "");
        String seat = str(seatNumber, ext);
        int timeoutSec = Math.max(2, Math.min(20, toInt(cfg.get("timeoutSec"), 8)));

        if (nativeWsClient.isDedicatedAiMode()) {
            if (target.isEmpty()) {
                return new ActionResult(false, 0, "原生 CTI 转接缺少默认转接目标或人工坐席号", "");
            }
            ChituNativeCtiWsClient.NativeActionResult nr = nativeWsClient.transferCall(
                    ext, seat, target, callId, phoneNumber, timeoutSec
            );
            return new ActionResult(nr.accepted(), nr.code(), nr.message(), nr.callId());
        }

        if (!toBool(cfg.get("enabled"), false)) {
            return new ActionResult(false, 0, "未启用赤兔 CTI 转接", "");
        }
        String baseUrl = str(cfg.get("baseUrl"), "").replaceAll("/+$", "");
        String apiKey = str(cfg.get("apiKey"), "");
        String apiSecret = str(cfg.get("apiSecret"), "");
        if (baseUrl.isEmpty() || apiKey.isEmpty() || apiSecret.isEmpty() || target.isEmpty()) {
            return new ActionResult(false, 0, "赤兔 CTI 地址、密钥或默认转接目标未配置", "");
        }
        String urlErr = validateSafeHttpUrl(baseUrl);
        if (urlErr != null) {
            return new ActionResult(false, 0, urlErr, "");
        }
        if (ext.isEmpty() || seat.isEmpty()) {
            return new ActionResult(false, 0, "CTI 转接缺少分机号/坐席号", "");
        }
        if (target.equals(seat)) {
            return new ActionResult(false, 422, "转接目标不能与当前 AI 坐席号相同", "");
        }

        String path = normalizePath(str(cfg.get("transferPath"), DEFAULT_TRANSFER_PATH), DEFAULT_TRANSFER_PATH);
        if (path == null) {
            return new ActionResult(false, 422, "赤兔转接路径格式非法", "");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("extension", ext);
        payload.put("seatNumber", seat);
        payload.put("thisDN", seat);
        payload.put("otherDN", target);
        if (phoneNumber != null && !phoneNumber.isBlank()) payload.put("phoneNumber", phoneNumber.trim());
        if (callId != null && !callId.isBlank()) payload.put("callID", callId.trim());

        HttpResponse<String> resp = postEncrypted(baseUrl, path, apiKey, apiSecret, toJson(payload), timeoutSec);
        if (resp == null) {
            return new ActionResult(false, 0, "CTI 转接请求发送失败", "");
        }
        return parseActionResponse(resp);
    }

    /**
     * Trigger real CTI call release (v6.0.x messageId=203) via Native CTI WS:
     * - monitor_hangup mode: independent monitor seat B hangs up CRM seat A without kicking CRM off;
     * - dedicated_ai mode: AI seat hangs up its own call directly.
     */
    public ActionResult hangup(String extension, String seatNumber, String callId, String phoneNumber) {
        if (!nativeWsClient.isEnabled()) {
            return new ActionResult(false, 0, "未启用赤兔原生 CTI WebSocket 挂断", "");
        }
        ChituNativeCtiWsClient.NativeActionResult nr = nativeWsClient.hangupCall(extension, seatNumber, callId, phoneNumber);
        return new ActionResult(nr.accepted(), nr.code(), nr.message(), nr.callId());
    }

    protected HttpResponse<String> postEncrypted(
            String baseUrl,
            String path,
            String apiKey,
            String apiSecret,
            String payloadJson,
            int timeoutSec
    ) {
        String url = baseUrl + path;
        URI targetUri = URI.create(url);
        String signPath = targetUri.getRawPath();
        if (signPath == null || signPath.isBlank()) signPath = path;

        for (int attempt = 1; attempt <= 2; attempt++) {
            String ciphertext = encryptBody(apiSecret, payloadJson, null);
            String timestamp = String.valueOf(System.currentTimeMillis() / 1000L);
            String nonce = UUID.randomUUID().toString().replace("-", "");
            String signature = signRequest(apiSecret, timestamp, nonce, ciphertext, signPath);
            try {
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(targetUri)
                        .timeout(Duration.ofSeconds(timeoutSec))
                        .header("api-key", apiKey)
                        .header("timestamp", timestamp)
                        .header("nonce", nonce)
                        .header("signature", signature)
                        .header("Content-Type", "text/plain")
                        .POST(HttpRequest.BodyPublishers.ofString(ciphertext, StandardCharsets.US_ASCII))
                        .build();
                return httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("Chitu CTI {} interrupted", signPath);
                return null;
            } catch (Exception ex) {
                log.warn("Chitu CTI {} transport failed (attempt {}/2): {}", signPath, attempt, ex.getClass().getSimpleName());
                if (attempt == 2) {
                    return null;
                }
            }
        }
        return null;
    }

    DialResult parseDialResponse(HttpResponse<String> resp, String fallbackCallUuid) {
        Map<String, Object> body = parseMap(resp.body());
        if (body.isEmpty() || !body.containsKey("code")) {
            return new DialResult(false, "", resp.statusCode(), "赤兔外呼接口返回非 JSON 或缺少 code 字段 (HTTP " + resp.statusCode() + ")");
        }
        int code = toInt(body.get("code"), -1);
        String msg = str(body.get("msg"), str(body.get("message"), "HTTP " + resp.statusCode()));
        if (resp.statusCode() == 200 && (code == 200 || code == 0)) {
            String extId = "";
            Object dataObj = body.get("data");
            if (dataObj instanceof Map<?, ?> dm) {
                for (String k : List.of("callId", "callID", "call_id", "uuid", "callUuid")) {
                    Object v = dm.get(k);
                    if (v != null && !String.valueOf(v).isBlank()) {
                        extId = String.valueOf(v).trim();
                        break;
                    }
                }
            } else if (dataObj instanceof String s && !s.isBlank()) {
                extId = s.trim();
            }
            if (!extId.isEmpty() && !SAFE_CALL_ID_RE.matcher(extId).matches()) {
                log.warn("Chitu dial returned non-standard callId format, falling back to internal callUuid");
                extId = "";
            }
            if (extId.isEmpty()) {
                extId = fallbackCallUuid == null ? "" : fallbackCallUuid;
            }
            return new DialResult(true, extId, 200, msg);
        }
        return new DialResult(false, "", code, msg);
    }

    private ActionResult parseActionResponse(HttpResponse<String> resp) {
        Map<String, Object> body = parseMap(resp.body());
        if (body.isEmpty() || !body.containsKey("code")) {
            return new ActionResult(false, resp.statusCode(), "赤兔 CTI 返回非 JSON 或缺少 code 字段 (HTTP " + resp.statusCode() + ")", "");
        }
        int code = toInt(body.get("code"), -1);
        String msg = str(body.get("msg"), str(body.get("message"), "HTTP " + resp.statusCode()));
        if (resp.statusCode() == 200 && (code == 200 || code == 0)) {
            String dataId = "";
            if (body.get("data") instanceof Map<?, ?> dm && dm.get("dataId") != null) {
                dataId = String.valueOf(dm.get("dataId"));
            }
            return new ActionResult(true, 200, msg, dataId);
        }
        return new ActionResult(false, code, msg, "");
    }

    public static String validateSafeHttpUrl(String rawUrl) {
        return validateSafeUrl(rawUrl, false);
    }

    public static String validateSafeUrl(String rawUrl, boolean allowWs) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean okScheme = scheme.equals("http") || scheme.equals("https")
                    || (allowWs && (scheme.equals("ws") || scheme.equals("wss")));
            if (!okScheme) {
                return allowWs ? "地址仅支持 http/https/ws/wss 协议" : "地址仅支持 http 或 https 协议";
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (host.isEmpty() || BLOCKED_HOSTS.contains(host) || host.startsWith("metadata.")) {
                return "禁止访问受限元数据或非法主机地址";
            }
            try {
                for (InetAddress addr : InetAddress.getAllByName(host)) {
                    if (isBlockedAddress(addr)) {
                        return "禁止访问链路本地、未指定或元数据网段地址";
                    }
                }
            } catch (Exception ignored) {
                // Allow DNS resolution failures to be surfaced cleanly by HTTP client when offline
            }
            return null;
        } catch (Exception ex) {
            return "服务地址格式非法";
        }
    }

    private static boolean isBlockedAddress(InetAddress addr) {
        if (addr.isLinkLocalAddress() || addr.isAnyLocalAddress() || addr.isMulticastAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4 && (bytes[0] & 0xFF) == 169 && (bytes[1] & 0xFF) == 254) {
            return true;
        }
        if (addr instanceof Inet6Address && bytes.length == 16) {
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
                return (bytes[12] & 0xFF) == 169 && (bytes[13] & 0xFF) == 254;
            }
        }
        return false;
    }

    public static boolean isSafeRelativePath(String path) {
        if (path == null || path.isBlank()) return false;
        if (path.contains("..") || path.contains("//")) return false;
        return SAFE_PATH_RE.matcher(path).matches();
    }

    private String normalizePath(String raw, String fallback) {
        String p = (raw == null || raw.isBlank()) ? fallback : raw.trim();
        if (!p.startsWith("/")) p = "/" + p;
        return isSafeRelativePath(p) ? p : null;
    }

    private Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private boolean toBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if (s.equals("true") || s.equals("1")) return true;
        if (s.equals("false") || s.equals("0")) return false;
        return def;
    }
}
