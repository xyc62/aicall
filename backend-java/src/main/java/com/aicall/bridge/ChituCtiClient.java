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
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
    public static final String RECORD_QUERY_PATH = "/6.0.x/query/queryCallRecordDetail";
    /** 6.18 通话记录列表: locates a call by extension + callee number + time window when its callId is unknown. */
    public static final String RECORDS_QUERY_PATH = "/6.0.x/query/queryCallRecords";
    /** Default port of the Chitu 6.0.x query service on the CTI host. */
    static final int RECORD_QUERY_PORT = 8098;
    /** Default port that serves the Chitu recording files on the CTI host. */
    static final int RECORD_AUDIO_PORT = 8181;
    private static final int RECORD_QUERY_TIMEOUT_SEC = 8;
    /** call_record.audio_path is VARCHAR(255): a longer playback address could never be stored. */
    private static final int MAX_AUDIO_URL_LEN = 255;
    /** call_record.external_call_id is VARCHAR(64). */
    private static final int MAX_CALL_ID_LEN = 64;
    /** Time format of the startTime / endTime request fields and of the startStamp / answerStamp response fields. */
    private static final DateTimeFormatter CDR_TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 6.18 is asked for the calls that began from two minutes before to five minutes after the call's own start. */
    private static final int RECORDS_LOOKUP_BEFORE_MIN = 2;
    private static final int RECORDS_LOOKUP_AFTER_MIN = 5;
    private static final String RECORDS_PAGE_SIZE = "10";
    /** Cleans a callee number the same way leads are cleaned before dialing, so dnis is what CTI was given. */
    private static final Pattern NON_PHONE_CHARS_RE = Pattern.compile("[^0-9+]");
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
     * Outcome of a Chitu 6.0.x recording lookup. When {@code ok} is true {@code audioUrl} is the address the
     * recording is served from and {@code filename} the relative path Chitu reported; otherwise {@code message}
     * says why ({@code code} is the Chitu business code, or 0 when the query itself did not complete).
     */
    public record RecordDetailResult(boolean ok, int code, String message, String filename, String audioUrl) {}

    /**
     * Outcome of a Chitu 6.18 {@code queryCallRecords} lookup. When {@code ok} is true the call record was found:
     * {@code ctiCallId} is Chitu's real callId ("" when the row does not carry one) and {@code hangupCause} /
     * {@code billsec} are what Chitu reported (0 when absent). {@code audioUrl} is the address the recording is
     * served from, "" when the call has no recording or the file cannot be used. When {@code ok} is false
     * {@code message} says why ({@code code} is the Chitu business code, or 0 when the query itself did not complete).
     */
    public record CallRecordMatchResult(
            boolean ok, String ctiCallId, String filename, String audioUrl, String hangupCause, int billsec, String message
    ) {}

    /** Recording address built from a Chitu filename: {@code audioUrl} is "" when {@code error} says why not. */
    private record BuiltRecordingUrl(String filename, String audioUrl, String error) {
        boolean ok() { return !audioUrl.isEmpty(); }
    }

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

    // ==================== 6.0.x recording lookup (remote recording replaces the short-lived local WAV) ====================

    /**
     * Base URL of the Chitu 6.0.x record query service, or "" when it cannot be resolved.
     * An explicitly configured {@code recordQueryBaseUrl} wins; otherwise the host of {@code nativeWsUrl}
     * (then of {@code baseUrl}) is reused on the default query port. An explicit value that is not a plain
     * http(s) base URL disables the lookup rather than being silently swapped for a derived one.
     */
    public String resolveRecordQueryBaseUrl(Map<String, Object> cfg) {
        Map<String, Object> safe = cfg == null ? Map.of() : cfg;
        String rawExplicit = str(safe.get("recordQueryBaseUrl"), "");
        if (!rawExplicit.isEmpty()) {
            return configuredHttpBase(rawExplicit);
        }
        String host = hostOrNull(str(safe.get("nativeWsUrl"), ""));
        if (host == null) host = hostOrNull(str(safe.get("baseUrl"), ""));
        return host == null ? "" : "http://" + host + ":" + RECORD_QUERY_PORT;
    }

    /**
     * Base URL the Chitu recording files are served from, or "" when it cannot be resolved.
     * An explicitly configured {@code recordAudioBaseUrl} wins; otherwise the host of {@code recordQueryBaseUrl}
     * (then of {@code nativeWsUrl}, then of {@code baseUrl}) is reused on the default playback port.
     */
    public String resolveRecordAudioBaseUrl(Map<String, Object> cfg) {
        Map<String, Object> safe = cfg == null ? Map.of() : cfg;
        String rawExplicit = str(safe.get("recordAudioBaseUrl"), "");
        if (!rawExplicit.isEmpty()) {
            return configuredHttpBase(rawExplicit);
        }
        String host = hostOrNull(str(safe.get("recordQueryBaseUrl"), ""));
        if (host == null) host = hostOrNull(str(safe.get("nativeWsUrl"), ""));
        if (host == null) host = hostOrNull(str(safe.get("baseUrl"), ""));
        return host == null ? "" : "http://" + host + ":" + RECORD_AUDIO_PORT;
    }

    /**
     * Look up the recording of a finished call through {@code POST {base}/6.0.x/query/queryCallRecordDetail}
     * and return the address the file is served from ({@code {recordAudioBaseUrl}/{filename}}).
     * Transport and business failures are reported through {@link RecordDetailResult}, not thrown.
     */
    public RecordDetailResult queryCallRecordDetail(String callId) {
        String safeCallId = callId == null ? "" : callId.trim();
        if (safeCallId.isEmpty()) {
            return new RecordDetailResult(false, 0, "缺少赤兔 callId", "", "");
        }
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        String queryBaseUrl = resolveRecordQueryBaseUrl(cfg);
        if (queryBaseUrl.isEmpty()) {
            return new RecordDetailResult(false, 0, "赤兔录音查询地址未配置或格式非法", "", "");
        }
        String urlErr = validateSafeHttpUrl(queryBaseUrl);
        if (urlErr != null) {
            return new RecordDetailResult(false, 0, "赤兔录音查询地址未通过安全校验：" + urlErr, "", "");
        }
        String audioBaseUrl = resolveRecordAudioBaseUrl(cfg);
        if (audioBaseUrl.isEmpty()) {
            return new RecordDetailResult(false, 0, "赤兔录音播放基址未配置或格式非法", "", "");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("callId", safeCallId);
        payload.put("actionID", UUID.randomUUID().toString());
        HttpResponse<String> resp;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(queryBaseUrl + RECORD_QUERY_PATH))
                    .timeout(Duration.ofSeconds(RECORD_QUERY_TIMEOUT_SEC))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(payload), StandardCharsets.UTF_8))
                    .build();
            resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new RecordDetailResult(false, 0, "赤兔录音查询被中断", "", "");
        } catch (Exception ex) {
            log.warn("Chitu record query transport failed: {}", ex.getClass().getSimpleName());
            return new RecordDetailResult(false, 0, "赤兔录音查询请求发送失败（" + ex.getClass().getSimpleName() + "）", "", "");
        }
        return parseRecordDetailResponse(resp, audioBaseUrl);
    }

    /**
     * Whether {@code url} may be fetched as a Chitu recording: plain http(s) without credentials, on the host the
     * configured recording base resolves to, and not a metadata/link-local style address. Playback proxies whatever
     * is stored in {@code call_record.audio_path}, so this is what keeps that column from becoming an SSRF sink.
     */
    public boolean isAllowedRemoteRecordingUrl(String url) {
        if (url == null || url.isBlank()) return false;
        String raw = url.trim();
        if (validateSafeHttpUrl(raw) != null) return false;
        String audioBase = resolveRecordAudioBaseUrl(configService.getDecryptedSection("cti"));
        if (audioBase.isEmpty()) return false;
        try {
            URI target = URI.create(raw);
            URI base = URI.create(audioBase);
            String targetScheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
            String baseScheme = base.getScheme() == null ? "" : base.getScheme().toLowerCase(Locale.ROOT);
            if (!targetScheme.equals(baseScheme)) return false;
            if (target.getRawUserInfo() != null) return false;
            if (target.getRawQuery() != null || target.getRawFragment() != null) return false;
            String targetHost = target.getHost() == null ? "" : target.getHost().toLowerCase(Locale.ROOT);
            String baseHost = base.getHost() == null ? "" : base.getHost().toLowerCase(Locale.ROOT);
            if (targetHost.isEmpty() || !targetHost.equals(baseHost)) return false;
            int targetPort = target.getPort() > 0 ? target.getPort() : ("https".equals(targetScheme) ? 443 : 80);
            int basePort = base.getPort() > 0 ? base.getPort() : ("https".equals(baseScheme) ? 443 : 80);
            if (targetPort != basePort) return false;
            String basePath = base.getRawPath() == null ? "" : base.getRawPath();
            String targetPath = target.getRawPath() == null ? "" : target.getRawPath();
            if (!basePath.isEmpty() && !basePath.equals("/")) {
                String normalizedBase = basePath.endsWith("/") ? basePath : basePath + "/";
                if (!targetPath.startsWith(normalizedBase)) return false;
            }
            String lowerPath = targetPath.toLowerCase(Locale.ROOT);
            return !lowerPath.contains("..") && !lowerPath.contains("%2e");
        } catch (Exception ignored) {
            return false;
        }
    }

    RecordDetailResult parseRecordDetailResponse(HttpResponse<String> resp, String audioBaseUrl) {
        int httpStatus = resp.statusCode();
        Map<String, Object> body = parseMap(resp.body());
        if (body.isEmpty() || !body.containsKey("code")) {
            return new RecordDetailResult(false, httpStatus,
                    "赤兔录音查询接口返回非 JSON 或缺少 code 字段 (HTTP " + httpStatus + ")", "", "");
        }
        int code = toInt(body.get("code"), -1);
        String msg = str(body.get("msg"), str(body.get("message"), "HTTP " + httpStatus));
        if (httpStatus != 200 || code != 200) {
            return new RecordDetailResult(false, code, msg, "", "");
        }
        BuiltRecordingUrl built = buildRecordingUrl(firstRecordFilename(body.get("data")), audioBaseUrl);
        if (built.filename().isEmpty()) {
            return new RecordDetailResult(false, code, "赤兔未返回该通话的录音文件", "", "");
        }
        if (!built.ok()) {
            return new RecordDetailResult(false, code, built.error(), built.filename(), "");
        }
        return new RecordDetailResult(true, code, msg, built.filename(), built.audioUrl());
    }

    /**
     * Address a Chitu recording is served from ({@code {audioBaseUrl}/{filename}}), or an empty {@code audioUrl}
     * with {@code error} saying why: the file is not a usable relative path, the address would not fit
     * {@code call_record.audio_path}, or it is not a plain http(s) address.
     */
    private static BuiltRecordingUrl buildRecordingUrl(String rawFilename, String audioBaseUrl) {
        String filename = sanitizeRecordFilename(rawFilename);
        if (filename.isEmpty()) return new BuiltRecordingUrl("", "", "");
        String audioUrl = audioBaseUrl + "/" + encodePathSegments(filename);
        if (audioUrl.length() > MAX_AUDIO_URL_LEN) {
            return new BuiltRecordingUrl(filename, "", "赤兔录音地址超过 255 字符，无法保存");
        }
        String urlErr = validateSafeHttpUrl(audioUrl);
        if (urlErr != null) {
            return new BuiltRecordingUrl(filename, "", "赤兔录音地址未通过安全校验：" + urlErr);
        }
        return new BuiltRecordingUrl(filename, audioUrl, "");
    }

    // ==================== 6.0.x real callId / recording learned from CTI events or the 6.18 call record list ====================

    /**
     * Chinese wording of a Chitu 6.0.x {@code hangupCause} for {@code call_record.outcome}. A value that is not one
     * of the documented causes is returned as it is, so that nothing known is ever dropped; "" stays "".
     */
    public static String mapHangupCauseToZh(String cause) {
        if (cause == null) return "";
        String c = cause.trim();
        if (c.isEmpty()) return "";
        return switch (c.toUpperCase(Locale.ROOT)) {
            case "SEND_BYE" -> "主叫挂断";
            case "RECV_BYE" -> "被叫挂断";
            case "CALL_REJECTED" -> "被叫拒接";
            case "NO_ANSWER" -> "无应答";
            case "NO_USER_RESPONSE" -> "被叫无响应";
            case "USER_BUSY" -> "用户忙";
            case "UNALLOCATED_NUMBER" -> "空号";
            case "NO_ROUTE_DESTINATION" -> "空号/呼叫不可达";
            case "USER_NOT_REGISTERED" -> "线路未注册";
            case "NORMAL_RELEASE", "NORMAL_CLEARING" -> "正常挂断";
            case "TIMEOUT" -> "呼叫超时";
            case "CALL_FAILED", "NORMAL_TEMPORARY_FAILURE", "NORMAL_UNSPECIFIED", "RECOVERY_ON_TIMER_EXPIRE" -> "呼叫失败";
            default -> c;
        };
    }

    /**
     * Whether a hang-up reason means the number can never be reached ({@code UNALLOCATED_NUMBER},
     * {@code NO_ROUTE_DESTINATION}, or their Chinese wording), so that redialing it is pointless.
     */
    public static boolean isUnretryableHangupCause(String cause) {
        if (cause == null) return false;
        String lower = cause.trim().toLowerCase(Locale.ROOT);
        return lower.contains("unallocated_number") || lower.contains("no_route_destination")
                || lower.contains("空号") || lower.contains("不可达");
    }

    /**
     * Chitu tenant (资源组编号) a line's extension belongs to. An explicitly configured {@code tenantId} (then
     * {@code chituTenantId}) wins; otherwise it is the numeric prefix of a {@code tenant_extension} DN such as
     * {@code 10021_1002}; failing that, the tenant of the native CTI seats ({@code nativeTenantId}). "" when none is
     * known.
     */
    public static String extractTenantIdFromExtension(String extOrUsername, Map<String, Object> ctiCfg) {
        Map<String, Object> safe = ctiCfg == null ? Map.of() : ctiCfg;
        String configured = str(safe.get("tenantId"), "");
        if (configured.isEmpty()) configured = str(safe.get("chituTenantId"), "");
        if (!configured.isEmpty()) return configured;
        String ext = str(extOrUsername, "");
        int idx = ext.indexOf('_');
        if (idx > 0) {
            String prefix = ext.substring(0, idx);
            boolean numeric = true;
            for (int i = 0; i < prefix.length(); i++) {
                if (!Character.isDigit(prefix.charAt(i))) {
                    numeric = false;
                    break;
                }
            }
            if (numeric) return prefix;
        }
        return str(safe.get("nativeTenantId"), "");
    }

    /**
     * Address the recording {@code filename} names, e.g. as pushed by the CTI 589 / 519 / 515 events, or "" when it
     * cannot be used: not a plain relative path, too long for {@code call_record.audio_path}, or not served from the
     * configured recording base.
     */
    public String buildRemoteRecordingUrl(String filename) {
        BuiltRecordingUrl built = buildRecordingUrl(filename, resolveRecordAudioBaseUrl(configService.getDecryptedSection("cti")));
        if (!built.ok() || !isAllowedRemoteRecordingUrl(built.audioUrl())) return "";
        return built.audioUrl();
    }

    /**
     * Look up the Chitu call record of a call whose callId is not known here (for example a SIP line where only the
     * client's own SIP Call-ID was stored) through {@code POST {base}/6.0.x/query/queryCallRecords}, asking for the
     * calls of {@code extension} to {@code phone} that began around {@code startedAt}. Of those, the one whose
     * {@code startStamp} is closest to {@code startedAt} is returned with Chitu's real {@code ctiCallId}, the address
     * of its recording and its {@code hangupCause}. Failures are reported through
     * {@link CallRecordMatchResult}, not thrown.
     */
    public CallRecordMatchResult queryCallRecordsByExtAndPhone(
            String tenantId, String extension, String phone, LocalDateTime startedAt) {
        return queryCallRecordsByExtAndPhone(tenantId, extension, phone, startedAt, null);
    }

    /**
     * Same lookup, checked against the answered state of the call when it is known: a call that was never answered
     * is not matched to a connected call record (and the other way round), so a failed attempt is never given the
     * recording of a later call to the same number. {@code answered == null} skips the check.
     */
    public CallRecordMatchResult queryCallRecordsByExtAndPhone(
            String tenantId, String extension, String phone, LocalDateTime startedAt, Boolean answered) {
        String safeTenant = str(tenantId, "");
        String safeExt = str(extension, "");
        String safePhone = cleanCalleeNumber(phone);
        if (safeTenant.isEmpty()) return matchFail(0, "缺少赤兔资源组编号 (tenantId)，无法按分机反查通话记录");
        if (safeExt.isEmpty()) return matchFail(0, "缺少分机号，无法反查赤兔通话记录");
        if (safePhone.isEmpty()) return matchFail(0, "缺少被叫号码，无法反查赤兔通话记录");
        if (startedAt == null) return matchFail(0, "缺少通话开始时间，无法反查赤兔通话记录");

        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        String queryBaseUrl = resolveRecordQueryBaseUrl(cfg);
        if (queryBaseUrl.isEmpty()) {
            return matchFail(0, "赤兔录音查询地址未配置或格式非法");
        }
        String urlErr = validateSafeHttpUrl(queryBaseUrl);
        if (urlErr != null) {
            return matchFail(0, "赤兔录音查询地址未通过安全校验：" + urlErr);
        }
        String audioBaseUrl = resolveRecordAudioBaseUrl(cfg);
        if (audioBaseUrl.isEmpty()) {
            return matchFail(0, "赤兔录音播放基址未配置或格式非法");
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("actionID", UUID.randomUUID().toString());
        payload.put("tenantId", tenantIdParam(safeTenant));
        payload.put("extension", safeExt);
        payload.put("dnis", safePhone);
        payload.put("startTime", startedAt.minusMinutes(RECORDS_LOOKUP_BEFORE_MIN).format(CDR_TIME_FORMAT));
        payload.put("endTime", startedAt.plusMinutes(RECORDS_LOOKUP_AFTER_MIN).format(CDR_TIME_FORMAT));
        payload.put("currentPage", "1");
        payload.put("pageSize", RECORDS_PAGE_SIZE);

        HttpResponse<String> resp;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(queryBaseUrl + RECORDS_QUERY_PATH))
                    .timeout(Duration.ofSeconds(RECORD_QUERY_TIMEOUT_SEC))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(toJson(payload), StandardCharsets.UTF_8))
                    .build();
            resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return matchFail(0, "赤兔通话记录查询被中断");
        } catch (Exception ex) {
            log.warn("Chitu call records query transport failed: {}", ex.getClass().getSimpleName());
            return matchFail(0, "赤兔通话记录查询请求发送失败（" + ex.getClass().getSimpleName() + "）");
        }
        return parseCallRecordsResponse(resp, startedAt, answered, audioBaseUrl);
    }

    /** The tenant as the 6.18 request wants it (Long), or as it was given when it is not a number. */
    private static Object tenantIdParam(String tenantId) {
        try {
            return Long.parseLong(tenantId);
        } catch (NumberFormatException ex) {
            // Chitu's own request sample sends the tenant as a string too, so let CTI judge the value
            return tenantId;
        }
    }

    /** Callee number reduced to what CTI was given when dialing (digits, a leading + kept). */
    private static String cleanCalleeNumber(String phone) {
        if (phone == null) return "";
        String digits = NON_PHONE_CHARS_RE.matcher(phone.trim()).replaceAll("");
        return digits.length() > 32 ? digits.substring(digits.length() - 32) : digits;
    }

    private static CallRecordMatchResult matchFail(int code, String message) {
        return new CallRecordMatchResult(false, "", "", "", "", 0, message);
    }

    CallRecordMatchResult parseCallRecordsResponse(
            HttpResponse<String> resp, LocalDateTime startedAt, Boolean answered, String audioBaseUrl) {
        int httpStatus = resp.statusCode();
        Map<String, Object> body = parseMap(resp.body());
        if (body.isEmpty() || !body.containsKey("code")) {
            return matchFail(httpStatus, "赤兔通话记录查询接口返回非 JSON 或缺少 code 字段 (HTTP " + httpStatus + ")");
        }
        int code = toInt(body.get("code"), -1);
        String msg = str(body.get("msg"), str(body.get("message"), "HTTP " + httpStatus));
        if (httpStatus != 200 || code != 200) {
            return new CallRecordMatchResult(false, "", "", "", "", 0, msg);
        }
        Map<String, Object> picked = pickCallRecord(body.get("data"), startedAt, answered);
        if (picked == null) {
            return matchFail(code, "赤兔未返回该分机在时间窗内的通话记录");
        }
        String ctiCallId = recordText(picked, "ctiCallId", "callId", "callID", "call_id");
        if (ctiCallId.length() > MAX_CALL_ID_LEN) ctiCallId = "";
        BuiltRecordingUrl built = buildRecordingUrl(recordText(picked, "filename", "fileName"), audioBaseUrl);
        String audioUrl = built.ok() && isAllowedRemoteRecordingUrl(built.audioUrl()) ? built.audioUrl() : "";
        return new CallRecordMatchResult(true, ctiCallId, built.filename(), audioUrl,
                recordText(picked, "hangupCause"), toInt(picked.get("billsec"), 0), msg);
    }

    /**
     * The row of the 6.18 {@code data} array that describes the call: among the rows that carry a callId or a
     * recording and could belong to a call with the known {@code answered} state, the one whose {@code startStamp}
     * is closest to {@code startedAt}; when no row has a readable start time, the first such row.
     */
    private static Map<String, Object> pickCallRecord(Object data, LocalDateTime startedAt, Boolean answered) {
        if (!(data instanceof List<?> rows)) return null;
        Map<String, Object> nearest = null;
        Map<String, Object> firstUsable = null;
        long nearestDistanceMs = Long.MAX_VALUE;
        for (Object row : rows) {
            if (!(row instanceof Map<?, ?>)) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> record = (Map<String, Object>) row;
            if (recordText(record, "ctiCallId", "callId", "callID", "call_id").isEmpty()
                    && recordText(record, "filename", "fileName").isEmpty()) {
                continue;
            }
            if (!answerStateAgrees(record, answered)) continue;
            if (firstUsable == null) firstUsable = record;
            LocalDateTime started = parseCdrTime(record.get("startStamp"));
            if (started == null) continue;
            long distanceMs = Math.abs(Duration.between(startedAt, started).toMillis());
            if (nearest == null || distanceMs < nearestDistanceMs) {
                nearest = record;
                nearestDistanceMs = distanceMs;
            }
        }
        return nearest != null ? nearest : firstUsable;
    }

    /**
     * Whether a call record row can describe a call whose answered state is known. An unanswered call is never given
     * a connected call's record, nor the other way round. A row that does not say whether it was answered (no answer
     * stamp and no billsec), or an unknown state ({@code answered == null}), always can.
     */
    private static boolean answerStateAgrees(Map<String, Object> record, Boolean answered) {
        if (answered == null) return true;
        boolean hasAnswerStamp = parseCdrTime(record.get("answerStamp")) != null;
        int billsec = record.get("billsec") == null || String.valueOf(record.get("billsec")).isBlank()
                ? -1 : toInt(record.get("billsec"), -1);
        if (answered) {
            return billsec != 0 || hasAnswerStamp;
        }
        return billsec <= 0 && !hasAnswerStamp;
    }

    /** First non-blank value among {@code keys} of a call record row, or "". */
    private static String recordText(Map<String, Object> record, String... keys) {
        for (String key : keys) {
            String value = str(record.get(key), "");
            if (!value.isEmpty() && !"null".equalsIgnoreCase(value)) return value;
        }
        return "";
    }

    /** Start / answer / end time of a call record: {@code yyyy-MM-dd HH:mm:ss}, ISO, or epoch seconds / millis. */
    private static LocalDateTime parseCdrTime(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return epochTime(n.longValue());
        String s = String.valueOf(raw).trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        try {
            return LocalDateTime.parse(s.replace(' ', 'T'));
        } catch (Exception ignored) {
        }
        try {
            return epochTime(Long.parseLong(s));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static LocalDateTime epochTime(long epoch) {
        long millis = epoch < 100_000_000_000L ? epoch * 1000L : epoch;
        return Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    /** First non-blank {@code filename} of the {@code data} array, or "" when there is none. */
    private static String firstRecordFilename(Object data) {
        if (!(data instanceof List<?> items)) return "";
        for (Object item : items) {
            if (item instanceof Map<?, ?> record) {
                Object filename = record.get("filename");
                if (filename != null && !String.valueOf(filename).isBlank()) {
                    return String.valueOf(filename);
                }
            }
        }
        return "";
    }

    /**
     * Recording path reported by Chitu as a relative one (leading slashes dropped). Anything that could escape the
     * recording root or break the URL is rejected by returning "": "..", backslashes, control characters, whitespace
     * and a trailing slash.
     */
    static String sanitizeRecordFilename(String raw) {
        if (raw == null) return "";
        String name = raw.replaceAll("^/+", "");
        if (name.isEmpty() || name.endsWith("/") || name.contains("..")) return "";
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '\\' || Character.isISOControl(c) || Character.isWhitespace(c) || Character.isSpaceChar(c)) return "";
        }
        return name;
    }

    /** Percent-encode every path segment of {@code path}, leaving the {@code /} separators intact. */
    private static String encodePathSegments(String path) {
        StringBuilder out = new StringBuilder(path.length());
        for (String segment : path.split("/", -1)) {
            if (!out.isEmpty()) out.append('/');
            for (byte b : segment.getBytes(StandardCharsets.UTF_8)) {
                int c = b & 0xFF;
                boolean unreserved = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                        || c == '-' || c == '.' || c == '_' || c == '~';
                if (unreserved) {
                    out.append((char) c);
                } else {
                    out.append('%')
                            .append(Character.toUpperCase(Character.forDigit((c >>> 4) & 0xF, 16)))
                            .append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
                }
            }
        }
        return out.toString();
    }

    /**
     * Explicitly configured base URL reduced to {@code scheme://host[:port][/prefix]} without trailing slashes, or ""
     * when it is blank or not a plain http(s) URL: credentials, a query or fragment, other schemes and values that
     * do not parse are all rejected.
     */
    private static String configuredHttpBase(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String base = raw.trim().replaceAll("/+$", "");
        String scheme = schemeOf(base);
        boolean http = "http".equals(scheme) || "https".equals(scheme);
        return http && base.indexOf('?') < 0 && base.indexOf('#') < 0 && hostOrNull(base) != null ? base : "";
    }

    /** Lower-cased scheme of the URL, or "" when it has none or cannot be parsed. */
    private static String schemeOf(String rawUrl) {
        try {
            String scheme = URI.create(rawUrl.trim()).getScheme();
            return scheme == null ? "" : scheme.toLowerCase(Locale.ROOT);
        } catch (Exception ex) {
            return "";
        }
    }

    /**
     * Host of an http(s)/ws(s) URL (lower-case, IPv6 literals keep their brackets), or null when the URL is blank,
     * carries credentials, uses another scheme or cannot be parsed.
     */
    private static String hostOrNull(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean known = scheme.equals("http") || scheme.equals("https") || scheme.equals("ws") || scheme.equals("wss");
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (!known || host.isEmpty() || uri.getUserInfo() != null) return null;
            return host;
        } catch (Exception ex) {
            return null;
        }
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

    private static String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static int toInt(Object v, int def) {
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
