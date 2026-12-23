package com.aicall.bridge;

import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.SystemConfigService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Chitu Native CTI WebSocket Client (Callcenter Programmer's Guide v6.0.x, ws://<cti>:8097/websocket).
 *
 * Supports two conflict-free operating modes alongside CRM-logged seats:
 * 1. monitor_hangup (Recommended when human seats stay logged in on CRM):
 *    Logs in ONE independent supervisor/monitor seat B (messageId=100), subscribes to CRM seats
 *    via messageId=266, tracks live callIDs from messageId=588, and executes remote hangup via
 *    messageId=203 Scenario 2 (thisDN=seatB, otherDN=seatA, callID=x) without kicking CRM off.
 * 2. dedicated_ai (Dedicated AI seats that NEVER log in on CRM):
 *    Logs in AI seats (messageId=100), supports direct outbound dial (messageId=200 -> 505/506),
 *    self hangup (messageId=203 Scenario 1), and transfer to human/queue (messageId=215 -> 8888).
 *
 * Safety guarantees:
 * - Non-blocking serialized async WebSocket writes with timeout (never blocks onText listener or lifecycleLock).
 * - Immediate conflict circuit-breaker on messageId=4500 (reason=1) or errorCode 33/34 to prevent CRM kick-wars.
 * - Phone-verified monitored call matching so delayed hangup never terminates a subsequent call on the same seat.
 * - Call events (505 / 506 / 515 / 519 / 588 / 589 / 4500) are handed to {@link CtiEventListener}s on a private
 *   dispatcher thread, never on the WebSocket reader, so a slow or failing listener cannot affect dial / hang-up.
 */
@Service
public class ChituNativeCtiWsClient {
    private static final Logger log = LoggerFactory.getLogger(ChituNativeCtiWsClient.class);
    public static final String MODE_MONITOR_HANGUP = "monitor_hangup";
    public static final String MODE_DEDICATED_AI = "dedicated_ai";
    private static final int HEARTBEAT_INTERVAL_SEC = 25;
    private static final int RECONNECT_INTERVAL_SEC = 10;
    private static final long PONG_TIMEOUT_MS = 65_000L;
    private static final int MAX_FRAME_CHARS = 262_144;
    /** Call id keys in the order a message is read: the WebSocket / CRM spellings first, then the HTTP CDR ones. */
    private static final String[] CALL_ID_KEYS = {"callID", "callId", "call_id", "ctiCallId", "uuid"};
    /** Recording path keys, looked up in {@code attachDatas} first and then at the top level of a message. */
    private static final String[] RECORDING_FILE_KEYS = {"fileName", "filename", "recordFile", "record_file"};
    /** Peer number keys; {@code desinationNumber} is the spelling Chitu's FreeSWITCH CDR sends. */
    private static final String[] OTHER_DN_KEYS = {"otherDN", "DNIS", "dnis", "ANI", "ani",
            "desinationNumber", "destinationNumber", "originalDnis", "callerIdNumber", "originalAni"};

    public record MonitoredCall(
            String agentDn,
            String monitorExtension,
            String callId,
            String otherDn,
            int agentState,
            int callType,
            long updatedAtMs
    ) {}

    public record NativeDialResult(boolean accepted, String callId, int code, String message) {}

    public record NativeActionResult(boolean accepted, int code, String message, String callId) {}

    /**
     * Receives the call events (v6.0.x section 5) the CTI pushes on the WebSocket: 505 / 506 / 588 (call progress),
     * 589 / 519 / 515 (recording started / stopped, call released) and 4500 (seat logged out by CTI).
     *
     * Listeners are told about events one at a time, in arrival order, on a thread owned by this client, so they
     * never run on the WebSocket reader and whatever they do or throw cannot disturb dialling, hang-up or the
     * conflict circuit breaker. Register from a {@code @PostConstruct} (or a setter) rather than through a
     * constructor: this client sits below the CTI bridge, and a constructor-injected listener would close a cycle.
     */
    @FunctionalInterface
    public interface CtiEventListener {
        void onCtiCallEvent(CtiCallEvent event);
    }

    /**
     * One CTI call event with the fields the supported messages have in common; whatever a message does not carry
     * is "" (text) or 0 (numbers).
     *
     * @param agentDn     seat the event is about: {@code thisDN}, or {@code agentDN} for the 588 monitoring event
     * @param extension   extension of that seat ({@code monitorExtension} for 588)
     * @param otherDn     peer number: {@code otherDN}, else {@code DNIS}, else a CDR's {@code desinationNumber}
     * @param hangupCause {@code attachDatas.hangupCause} of the 515 release event
     * @param fileName    recording path of the 589 / 519 / 515 events ({@code fileName}, or a CDR's {@code recordFile})
     * @param durationSec {@code duration} of the 519 event, else a CDR's {@code billsec}
     * @param reasonCode  {@code reasonCode} of 588, or the {@code reason} of 4500 (1 = signed in elsewhere, 2 = account closed)
     */
    public record CtiCallEvent(
            int messageId,
            String tenantId,
            String agentDn,
            String extension,
            String otherDn,
            String callId,
            int callType,
            String hangupCause,
            String fileName,
            int durationSec,
            int reasonCode
    ) {}

    private static class PendingRequest {
        final int expectedMessageId;
        final String targetPhone;
        final String targetCallId;
        final CompletableFuture<NativeActionResult> future;

        PendingRequest(int expectedMessageId, String targetPhone, String targetCallId, CompletableFuture<NativeActionResult> future) {
            this.expectedMessageId = expectedMessageId;
            this.targetPhone = targetPhone == null ? "" : targetPhone;
            this.targetCallId = targetCallId == null ? "" : targetCallId;
            this.future = future;
        }
    }

    private class SeatSession implements WebSocket.Listener {
        final String seatDn;
        final String extension;
        final List<String> queues;
        final boolean monitorRole;
        final String wsUrl;
        final String tenantCode;
        final Set<String> monitoredTargets = ConcurrentHashMap.newKeySet();

        volatile WebSocket webSocket;
        volatile boolean connected = false;
        volatile boolean loggedIn = false;
        volatile boolean conflictHalted = false;
        volatile boolean closedByClient = false;
        volatile String lastStatus = "初始化";
        volatile long connectedAtMs = 0L;
        volatile long lastPingSentAtMs = 0L;
        volatile long lastPongAtMs = 0L;

        // Concurrent-safe active CTI call tracking (supports concurrencyLimit >= 2 & inbound 503/506)
        final Map<String, String> activeCallIdByPhone = new ConcurrentHashMap<>();
        final Map<String, String> activePhoneByCallId = new ConcurrentHashMap<>();
        volatile String lastActiveCallId = "";
        volatile String lastActivePeerPhone = "";

        final StringBuilder frameBuf = new StringBuilder();
        final AtomicBoolean connecting = new AtomicBoolean(false);
        final ConcurrentLinkedDeque<PendingRequest> pendingRequests = new ConcurrentLinkedDeque<>();
        final AtomicInteger reconnectAttempts = new AtomicInteger(0);
        final Object sendChainLock = new Object();
        CompletableFuture<Void> sendChain = CompletableFuture.completedFuture(null);

        SeatSession(String seatDn, String extension, List<String> queues, boolean monitorRole, String wsUrl, String tenantCode) {
            this.seatDn = seatDn;
            this.extension = extension;
            this.queues = queues;
            this.monitorRole = monitorRole;
            this.wsUrl = wsUrl;
            this.tenantCode = tenantCode;
        }

        void connectAsync() {
            if (closedByClient || conflictHalted || connected) return;
            if (!connecting.compareAndSet(false, true)) return;
            try {
                URI uri = URI.create(wsUrl);
                httpClient.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(uri, this)
                        .whenComplete((ws, err) -> {
                            connecting.set(false);
                            if (err != null) {
                                connected = false;
                                loggedIn = false;
                                Throwable root = err.getCause() != null ? err.getCause() : err;
                                lastStatus = "连接失败: " + root.getClass().getSimpleName();
                                log.debug("Chitu native CTI WS connect failed ({}): {}", seatDn, root.getMessage());
                                return;
                            }
                            if (closedByClient || conflictHalted || ws.isInputClosed() || ws.isOutputClosed()) {
                                closeSocketQuietly(ws, "Shutdown");
                                return;
                            }
                            this.webSocket = ws;
                            this.connected = true;
                            this.connectedAtMs = System.currentTimeMillis();
                            this.lastPongAtMs = this.connectedAtMs;
                            this.lastPingSentAtMs = 0L;
                            this.reconnectAttempts.set(0);
                            this.lastStatus = "已连接，正在签入...";
                            sendLoginAsync();
                        });
            } catch (Exception ex) {
                connecting.set(false);
                lastStatus = "连接参数异常: " + ex.getMessage();
            }
        }

        void sendLoginAsync() {
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("messageId", 100);
            inner.put("thisDN", seatDn);
            inner.put("extension", extension);
            inner.put("thisQueues", queues);
            inner.put("attachDatas", Map.of());
            sendEnvelopeAsync("login", inner);
        }

        void sendPingAsync() {
            if (!connected || webSocket == null || conflictHalted || closedByClient) return;
            lastPingSentAtMs = System.currentTimeMillis();
            Map<String, Object> env = new LinkedHashMap<>();
            env.put("thisDN", seatDn);
            env.put("type", "ping");
            env.put("message", "ping");
            sendRawJsonAsync(env);
        }

        void sendStartMonitorAsync(Collection<String> targets) {
            if (!monitorRole || !loggedIn || targets == null || targets.isEmpty()) return;
            List<String> clean = targets.stream()
                    .filter(s -> s != null && !s.isBlank() && !s.trim().equals(seatDn))
                    .map(String::trim)
                    .distinct()
                    .toList();
            if (clean.isEmpty()) return;
            monitoredTargets.addAll(clean);
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("messageId", 266);
            inner.put("thisDN", seatDn);
            inner.put("agentDNS", clean);
            sendEnvelopeAsync("request", inner);
        }

        /**
         * Non-blocking shutdown: queues 103 logout & close asynchronously so lifecycleLock never blocks.
         */
        void sendLogoutAndCloseAsync() {
            closedByClient = true;
            WebSocket ws = this.webSocket;
            boolean wasLoggedIn = this.connected && this.loggedIn && !this.conflictHalted;
            if (ws != null && wasLoggedIn) {
                Map<String, Object> inner = new LinkedHashMap<>();
                inner.put("messageId", 103);
                inner.put("thisDN", seatDn);
                inner.put("extension", extension);
                sendEnvelopeAsync("request", inner)
                        .orTimeout(1, TimeUnit.SECONDS)
                        .whenComplete((ok, err) -> closeSocketQuietly(ws, "Client shutdown"));
            } else if (ws != null) {
                closeSocketQuietly(ws, "Client shutdown");
            }
            connected = false;
            loggedIn = false;
            this.webSocket = null;
            activeCallIdByPhone.clear();
            activePhoneByCallId.clear();
            lastActiveCallId = "";
            lastActivePeerPhone = "";
            failAllPending("CTI 会话已关闭");
        }

        CompletableFuture<Boolean> sendEnvelopeAsync(String type, Map<String, Object> innerMessage) {
            try {
                Map<String, Object> env = new LinkedHashMap<>();
                env.put("thisDN", seatDn);
                env.put("type", type);
                env.put("message", objectMapper.writeValueAsString(innerMessage));
                return sendRawJsonAsync(env);
            } catch (Exception e) {
                log.debug("Failed to build CTI envelope for {}: {}", seatDn, e.getMessage());
                return CompletableFuture.completedFuture(false);
            }
        }

        /**
         * Serialized non-blocking WebSocket write with 3s timeout; safe to invoke from ANY thread including onText.
         */
        CompletableFuture<Boolean> sendRawJsonAsync(Map<String, Object> payload) {
            WebSocket ws = this.webSocket;
            if (ws == null || !connected) {
                return CompletableFuture.completedFuture(false);
            }
            final String text;
            try {
                text = objectMapper.writeValueAsString(payload);
            } catch (Exception e) {
                return CompletableFuture.completedFuture(false);
            }
            CompletableFuture<Boolean> result = new CompletableFuture<>();
            synchronized (sendChainLock) {
                sendChain = sendChain.thenCompose(ignored -> {
                    WebSocket current = this.webSocket;
                    if (current == null || !connected) {
                        result.complete(false);
                        return CompletableFuture.completedFuture(null);
                    }
                    return current.sendText(text, true)
                            .orTimeout(3, TimeUnit.SECONDS)
                            .handle((sentWs, err) -> {
                                if (err != null) {
                                    log.debug("CTI WS async send error ({}): {}", seatDn, err.getMessage());
                                    result.complete(false);
                                } else {
                                    result.complete(true);
                                }
                                return null;
                            });
                });
            }
            return result;
        }

        boolean sendEnvelopeSync(String type, Map<String, Object> innerMessage) {
            try {
                return Boolean.TRUE.equals(sendEnvelopeAsync(type, innerMessage).get(3, TimeUnit.SECONDS));
            } catch (Exception e) {
                return false;
            }
        }

        void recordActiveCall(String callId, String otherDn) {
            if (callId == null || callId.isBlank()) return;
            String cleanPhone = normalizeDigits(otherDn);
            activePhoneByCallId.put(callId, cleanPhone);
            if (!cleanPhone.isEmpty()) {
                activeCallIdByPhone.put(cleanPhone, callId);
            }
            lastActiveCallId = callId;
            if (!cleanPhone.isEmpty()) lastActivePeerPhone = cleanPhone;
        }

        void clearActiveCall(String callId) {
            if (callId == null || callId.isBlank()) return;
            String phone = activePhoneByCallId.remove(callId);
            if (phone != null && !phone.isEmpty()) {
                activeCallIdByPhone.remove(phone, callId);
            }
            if (callId.equals(lastActiveCallId)) {
                lastActiveCallId = "";
                lastActivePeerPhone = "";
            }
        }

        String resolveActiveCallId(String providedCallId, String customerPhone) {
            String prov = str(providedCallId, "");
            if (!prov.isEmpty() && activePhoneByCallId.containsKey(prov)) {
                return prov;
            }
            String cleanTarget = normalizeDigits(customerPhone);
            if (cleanTarget.length() >= 7) {
                String exact = activeCallIdByPhone.get(cleanTarget);
                if (exact != null && !exact.isBlank()) return exact;
                for (Map.Entry<String, String> e : activeCallIdByPhone.entrySet()) {
                    if (phoneTailMatches(e.getKey(), cleanTarget)) {
                        return e.getValue();
                    }
                }
            }
            if (!prov.isEmpty()) return prov;
            return lastActiveCallId;
        }

        private void failAllPending(String reason) {
            PendingRequest pr;
            while ((pr = pendingRequests.poll()) != null) {
                pr.future.complete(new NativeActionResult(false, 0, reason, ""));
            }
        }

        @Override
        public void onOpen(WebSocket ws) {
            ws.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (frameBuf.length() + data.length() > MAX_FRAME_CHARS) {
                frameBuf.setLength(0);
                ws.request(1);
                return null;
            }
            frameBuf.append(data);
            if (last) {
                String raw = frameBuf.toString();
                frameBuf.setLength(0);
                try {
                    handleServerMessage(this, raw);
                } catch (Exception ex) {
                    log.debug("CTI WS message parse error ({}): {}", seatDn, ex.getMessage());
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            frameBuf.setLength(0);
            if (this.webSocket == ws) {
                this.webSocket = null;
                this.connected = false;
                this.loggedIn = false;
            }
            if (!conflictHalted && !closedByClient) {
                lastStatus = "连接已断开 (code=" + statusCode + ")，等待重连";
            }
            failAllPending("CTI 连接已断开");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            frameBuf.setLength(0);
            if (this.webSocket == ws) {
                this.webSocket = null;
                this.connected = false;
                this.loggedIn = false;
            }
            if (!conflictHalted && !closedByClient) {
                lastStatus = "通信异常: " + error.getClass().getSimpleName();
            }
            failAllPending("CTI 通信异常");
        }
    }

    private final SystemConfigService configService;
    private final SipLineMapper lineMapper;
    private final SysUserMapper userMapper;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "chitu-native-cti-ws");
        t.setDaemon(true);
        return t;
    });

    private final Map<String, SeatSession> sessions = new ConcurrentHashMap<>();
    private final Map<String, MonitoredCall> monitoredCallsByAgent = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private final CopyOnWriteArrayList<CtiEventListener> ctiEventListeners = new CopyOnWriteArrayList<>();
    /** Bounded single-thread queue so listeners see CTI events in order without unbounded memory growth. */
    private final ExecutorService ctiEventDispatcher = new java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(1024),
            r -> {
                Thread t = new Thread(r, "chitu-native-cti-events");
                t.setDaemon(true);
                return t;
            },
            (r, ex) -> log.warn("Chitu CTI event queue full (1024), dropping event")
    );

    private volatile boolean enabled = false;
    private volatile String mode = MODE_MONITOR_HANGUP;
    private volatile String configuredUrl = "";
    private volatile String configuredTenant = "";
    private volatile String configuredMonitorSeat = "";
    private volatile String configuredCallerId = "";
    private volatile String configuredTransferIsHold = "2";
    private volatile List<String> configuredQueues = List.of();
    private volatile String lastGlobalError = "";

    public ChituNativeCtiWsClient(
            SystemConfigService configService,
            SipLineMapper lineMapper,
            SysUserMapper userMapper,
            ObjectMapper objectMapper
    ) {
        this.configService = configService;
        this.lineMapper = lineMapper;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void init() {
        scheduler.scheduleWithFixedDelay(this::heartbeatTick, HEARTBEAT_INTERVAL_SEC, HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::reconnectTick, RECONNECT_INTERVAL_SEC, RECONNECT_INTERVAL_SEC, TimeUnit.SECONDS);
        try {
            refreshFromConfig();
        } catch (Exception ex) {
            log.debug("Initial Chitu native CTI WS refresh skipped: {}", ex.getMessage());
        }
    }

    @PreDestroy
    public void shutdown() {
        synchronized (lifecycleLock) {
            closeAllSessionsLocked();
        }
        scheduler.shutdownNow();
        ctiEventDispatcher.shutdownNow();
    }

    /** Start delivering the CTI call events (505 / 506 / 515 / 519 / 588 / 589 / 4500) to {@code listener}. */
    public void addCtiEventListener(CtiEventListener listener) {
        if (listener != null) {
            ctiEventListeners.addIfAbsent(listener);
        }
    }

    /** Stop delivering CTI call events to {@code listener}; safe to call for a listener that was never added. */
    public void removeCtiEventListener(CtiEventListener listener) {
        if (listener != null) {
            ctiEventListeners.remove(listener);
        }
    }

    /**
     * Reload configuration from sys_config("cti") + enabled chitu_ws SipLines and reconcile WS sessions.
     */
    public void refreshFromConfig() {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        applyConfig(cfg);
    }

    public void applyConfig(Map<String, Object> cfg) {
        synchronized (lifecycleLock) {
            boolean nextEnabled = toBool(cfg.get("nativeWsEnabled"), false);
            String nextMode = normalizeMode(str(cfg.get("nativeWsMode"), MODE_MONITOR_HANGUP));
            String nextUrl = str(cfg.get("nativeWsUrl"), "");
            String nextTenant = str(cfg.get("nativeTenantId"), "");
            String nextMonitorSeat = str(cfg.get("monitorSeatDn"), "");
            String nextMonitorExt = str(cfg.get("monitorExtension"), "");
            String nextTargetsRaw = str(cfg.get("monitorTargetSeats"), "");
            String nextQueuesRaw = str(cfg.get("nativeQueues"), "");
            String nextCallerId = str(cfg.get("nativeCallerIdNumber"), "");
            String nextIsHold = normalizeIsHold(str(cfg.get("nativeTransferIsHold"), "2"));

            this.enabled = nextEnabled;
            this.mode = nextMode;
            this.configuredUrl = nextUrl;
            this.configuredTenant = nextTenant;
            this.configuredMonitorSeat = nextMonitorSeat;
            this.configuredCallerId = nextCallerId;
            this.configuredTransferIsHold = nextIsHold;
            this.configuredQueues = splitList(nextQueuesRaw);
            this.lastGlobalError = "";

            if (!nextEnabled || nextUrl.isBlank()) {
                closeAllSessionsLocked();
                return;
            }
            String urlErr = validateNativeWsUrl(nextUrl);
            if (urlErr != null) {
                this.lastGlobalError = urlErr;
                closeAllSessionsLocked();
                return;
            }

            closeAllSessionsLocked();

            if (MODE_MONITOR_HANGUP.equals(nextMode)) {
                if (nextMonitorSeat.isBlank()) {
                    this.lastGlobalError = "monitor_hangup 模式需填写独立监控坐席号 (monitorSeatDn)";
                    return;
                }
                String ext = nextMonitorExt.isBlank() ? extractExtension(nextMonitorSeat) : nextMonitorExt;
                String tenant = nextTenant.isBlank() ? extractTenant(nextMonitorSeat) : nextTenant;
                SeatSession mon = new SeatSession(nextMonitorSeat, ext, configuredQueues, true, nextUrl, tenant);
                mon.monitoredTargets.addAll(resolveMonitorTargets(nextTargetsRaw, nextMonitorSeat));
                sessions.put(nextMonitorSeat, mon);
                mon.connectAsync();
            } else {
                List<SipLine> lines = loadEnabledChituLines();
                for (SipLine line : lines) {
                    String seatDn = resolveLineSeatDn(line);
                    if (seatDn.isBlank() || sessions.containsKey(seatDn)) continue;
                    String ext = extractExtension(seatDn);
                    String tenant = nextTenant.isBlank() ? extractTenant(seatDn) : nextTenant;
                    SeatSession s = new SeatSession(seatDn, ext, configuredQueues, false, nextUrl, tenant);
                    sessions.put(seatDn, s);
                    s.connectAsync();
                }
            }
        }
    }

    public static String validateNativeWsUrl(String rawUrl) {
        String u = str(rawUrl, "");
        if (u.isEmpty()) return "请填写赤兔原生 CTI WebSocket 地址";
        String low = u.toLowerCase(Locale.ROOT);
        if (!low.startsWith("ws://") && !low.startsWith("wss://")) {
            return "原生 CTI WebSocket 地址必须以 ws:// 或 wss:// 开头";
        }
        return ChituCtiClient.validateSafeUrl(u, true);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getMode() {
        return mode;
    }

    public boolean isDedicatedAiMode() {
        return enabled && MODE_DEDICATED_AI.equals(mode);
    }

    public boolean isMonitorHangupMode() {
        return enabled && MODE_MONITOR_HANGUP.equals(mode);
    }

    /**
     * Dedicated AI Seat Outbound Dial (v6.0.x 4.6, messageId=200 -> waits for 505/506 callID or 9999 error).
     */
    public NativeDialResult dialOutbound(String seatDn, String extension, String calleePhone, String callerIdOverride, int timeoutSec) {
        if (!isDedicatedAiMode()) {
            return new NativeDialResult(false, "", 0, "原生 CTI 当前未处于独立 AI 坐席直拨模式 (dedicated_ai)");
        }
        String cleanSeat = str(seatDn, str(extension, ""));
        String cleanPhone = str(calleePhone, "");
        if (cleanSeat.isEmpty() || cleanPhone.isEmpty()) {
            return new NativeDialResult(false, "", 422, "原生 CTI 外呼缺少 AI 坐席号或被叫号码");
        }
        SeatSession sess = ensureDedicatedSession(cleanSeat, extension);
        if (sess == null) {
            return new NativeDialResult(false, "", 0, "无法建立原生 CTI 坐席会话：" + lastGlobalError);
        }
        if (sess.conflictHalted) {
            return new NativeDialResult(false, "", 34, sess.lastStatus);
        }
        if (!awaitSeatReady(sess, Math.min(timeoutSec, 6))) {
            return new NativeDialResult(false, "", 0, "AI 坐席 " + cleanSeat + " 尚未完成 CTI 签入（" + sess.lastStatus + "）");
        }

        CompletableFuture<NativeActionResult> fut = new CompletableFuture<>();
        PendingRequest pr = new PendingRequest(200, cleanPhone, "", fut);
        sess.pendingRequests.addLast(pr);

        Map<String, Object> attach = new LinkedHashMap<>();
        String tenant = sess.tenantCode.isBlank() ? configuredTenant : sess.tenantCode;
        if (!tenant.isBlank()) attach.put("cti-tenant-id", tenant);
        String callerId = str(callerIdOverride, configuredCallerId);
        if (!callerId.isBlank()) attach.put("caller_id_number", callerId);

        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("messageId", 200);
        inner.put("thisDN", sess.seatDn);
        inner.put("otherDN", cleanPhone);
        inner.put("attachDatas", attach);

        if (!sess.sendEnvelopeSync("request", inner)) {
            sess.pendingRequests.remove(pr);
            return new NativeDialResult(false, "", 0, "原生 CTI 外呼请求发送失败（连接不可用）");
        }

        try {
            NativeActionResult res = fut.get(Math.max(3, Math.min(20, timeoutSec)), TimeUnit.SECONDS);
            return new NativeDialResult(res.accepted(), res.callId(), res.code(), res.message());
        } catch (TimeoutException te) {
            sess.pendingRequests.remove(pr);
            return new NativeDialResult(false, "", 408, "等待赤兔 CTI 拨号事件 (505/506) 超时");
        } catch (Exception ex) {
            sess.pendingRequests.remove(pr);
            return new NativeDialResult(false, "", 500, "等待赤兔 CTI 拨号响应异常: " + ex.getClass().getSimpleName());
        }
    }

    /**
     * Release / Hangup a live call (v6.0.x 4.11, messageId=203).
     * - monitor_hangup mode: Scenario 2 (thisDN=monitorSeatB, otherDN=crmSeatA, callID=phone-verified from 588).
     * - dedicated_ai mode: Scenario 1 (thisDN=aiSeatA, otherDN=customerPhone, callID=CTI callID from 503/505/506).
     */
    public NativeActionResult hangupCall(String extension, String seatNumber, String callId, String customerPhone) {
        if (!enabled) {
            return new NativeActionResult(false, 0, "未启用赤兔原生 CTI WebSocket", "");
        }
        String targetSeat = str(seatNumber, str(extension, ""));
        if (MODE_MONITOR_HANGUP.equals(mode)) {
            SeatSession mon = sessions.get(configuredMonitorSeat);
            if (mon == null) {
                return new NativeActionResult(false, 0, "独立监控坐席尚未初始化", "");
            }
            if (mon.conflictHalted) {
                return new NativeActionResult(false, 34, mon.lastStatus, "");
            }
            if (!awaitSeatReady(mon, 4)) {
                return new NativeActionResult(false, 0, "独立监控坐席未就绪（" + mon.lastStatus + "）", "");
            }
            if (!targetSeat.isEmpty() && !mon.monitoredTargets.contains(targetSeat)) {
                mon.sendStartMonitorAsync(List.of(targetSeat));
            }
            MonitoredCall mc = findMonitoredCall(targetSeat, extension, customerPhone);
            String resolvedSeatDn = mc != null ? mc.agentDn() : targetSeat;
            String resolvedCallId = (mc != null && !mc.callId().isBlank()) ? mc.callId() : str(callId, "");
            if (resolvedSeatDn.isEmpty() || resolvedCallId.isEmpty()) {
                return new NativeActionResult(false, 4, "未从监控事件 (588) 匹配到坐席 " + targetSeat + " 对应客户的在途通话 callID", "");
            }
            Map<String, Object> inner = new LinkedHashMap<>();
            inner.put("messageId", 203);
            inner.put("thisDN", mon.seatDn);
            inner.put("callID", resolvedCallId);
            inner.put("otherDN", resolvedSeatDn);
            boolean sent = mon.sendEnvelopeSync("request", inner);
            return sent
                    ? new NativeActionResult(true, 203, "已通过监控坐席 " + mon.seatDn + " 下发远程挂断 (203)", resolvedCallId)
                    : new NativeActionResult(false, 0, "监控坐席发送挂断指令失败", resolvedCallId);
        }

        // dedicated_ai mode: Scenario 1
        SeatSession sess = sessions.get(targetSeat);
        if (sess == null && extension != null && !extension.isBlank()) {
            sess = findSessionByExtension(extension);
        }
        if (sess == null || !sess.loggedIn || sess.conflictHalted) {
            return new NativeActionResult(false, 0, "AI 坐席 " + targetSeat + " 未在线，无法执行原生 CTI 挂断", "");
        }
        String resolvedCallId = sess.resolveActiveCallId(callId, customerPhone);
        String resolvedOther = str(customerPhone, sess.lastActivePeerPhone);
        if (resolvedCallId.isEmpty()) {
            return new NativeActionResult(false, 4, "缺少 CTI 通话 callID，无法发送挂断 (203)", "");
        }
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("messageId", 203);
        inner.put("thisDN", sess.seatDn);
        inner.put("callID", resolvedCallId);
        inner.put("otherDN", resolvedOther);
        boolean sent = sess.sendEnvelopeSync("request", inner);
        return sent
                ? new NativeActionResult(true, 203, "已通过 AI 坐席 " + sess.seatDn + " 下发挂断指令 (203)", resolvedCallId)
                : new NativeActionResult(false, 0, "AI 坐席发送挂断指令失败", resolvedCallId);
    }

    /**
     * Transfer a live call from a Dedicated AI Seat to a human seat / queue / mobile (v6.0.x 4.12, messageId=215).
     */
    public NativeActionResult transferCall(String extension, String seatNumber, String targetDn, String callId, String customerPhone, int timeoutSec) {
        if (!isDedicatedAiMode()) {
            return new NativeActionResult(false, 0, "原生 CTI 非独立 AI 坐席模式，转接请走 CRM 开放接口", "");
        }
        String seat = str(seatNumber, str(extension, ""));
        String target = str(targetDn, "");
        if (seat.isEmpty() || target.isEmpty()) {
            return new NativeActionResult(false, 422, "原生 CTI 转接缺少 AI 坐席号或目标坐席/队列号", "");
        }
        if (seat.equals(target)) {
            return new NativeActionResult(false, 422, "转接目标不能与当前 AI 坐席号相同", "");
        }
        SeatSession sess = sessions.get(seat);
        if (sess == null && extension != null && !extension.isBlank()) {
            sess = findSessionByExtension(extension);
        }
        if (sess == null || !sess.loggedIn || sess.conflictHalted) {
            return new NativeActionResult(false, 0, "AI 坐席 " + seat + " 未签入 CTI，无法发起原生转接", "");
        }
        String resolvedCallId = sess.resolveActiveCallId(callId, customerPhone);
        String resolvedPhone = str(customerPhone, sess.lastActivePeerPhone);
        if (resolvedCallId.isEmpty()) {
            return new NativeActionResult(false, 4, "缺少 CTI 通话 callID，无法发送转接 (215)", "");
        }

        CompletableFuture<NativeActionResult> fut = new CompletableFuture<>();
        PendingRequest pr = new PendingRequest(215, target, resolvedCallId, fut);
        sess.pendingRequests.addLast(pr);

        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("messageId", 215);
        inner.put("thisDN", sess.seatDn);
        inner.put("callID", resolvedCallId);
        inner.put("otherDN", target);
        if (!resolvedPhone.isEmpty()) inner.put("phoneNumber", resolvedPhone);
        inner.put("attachDatas", Map.of("isHold", configuredTransferIsHold));

        if (!sess.sendEnvelopeSync("request", inner)) {
            sess.pendingRequests.remove(pr);
            return new NativeActionResult(false, 0, "原生 CTI 转接请求发送失败", resolvedCallId);
        }
        try {
            return fut.get(Math.max(3, Math.min(15, timeoutSec)), TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            sess.pendingRequests.remove(pr);
            return new NativeActionResult(false, 408, "等待赤兔 CTI 转接确认 (8888) 超时，未强制挂断当前通话", resolvedCallId);
        } catch (Exception ex) {
            sess.pendingRequests.remove(pr);
            return new NativeActionResult(false, 500, "原生 CTI 转接响应异常: " + ex.getClass().getSimpleName(), resolvedCallId);
        }
    }

    /**
     * Probe native CTI WebSocket config (TCP + WS handshake check without kicking CRM seats).
     */
    public Map<String, Object> probeConfig(Map<String, Object> cfg) {
        String url = str(cfg.get("nativeWsUrl"), "");
        String m = normalizeMode(str(cfg.get("nativeWsMode"), MODE_MONITOR_HANGUP));
        String monSeat = str(cfg.get("monitorSeatDn"), "");

        String urlErr = validateNativeWsUrl(url);
        if (urlErr != null) {
            return Map.of("ok", false, "target", "cti", "detail", urlErr);
        }
        if (MODE_MONITOR_HANGUP.equals(m) && monSeat.isEmpty()) {
            return Map.of("ok", false, "target", "cti", "detail", "监控代挂断模式 (monitor_hangup) 必须填写独立监控坐席号（不可与 CRM 人工坐席重复）");
        }

        if (url.equals(configuredUrl)) {
            for (SeatSession s : sessions.values()) {
                if (s.conflictHalted) {
                    return Map.of("ok", false, "target", "cti", "detail", "坐席 " + s.seatDn + " 存在登录冲突：" + s.lastStatus);
                }
            }
        }

        try {
            WebSocket ws = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(4))
                    .buildAsync(URI.create(url), new WebSocket.Listener() {})
                    .get(4, TimeUnit.SECONDS);
            closeSocketQuietly(ws, "Probe ok");
            String modeLabel = MODE_MONITOR_HANGUP.equals(m)
                    ? "独立监控坐席代挂断 (" + monSeat + ")"
                    : "独立 AI 坐席直连 CTI";
            return Map.of(
                    "ok", true,
                    "target", "cti",
                    "detail", "赤兔原生 CTI WebSocket 握手连通（模式：" + modeLabel + "，在线会话 " + countLoggedInSessions() + " 路）"
            );
        } catch (Exception ex) {
            Throwable root = ex.getCause() != null ? ex.getCause() : ex;
            return Map.of(
                    "ok", false,
                    "target", "cti",
                    "detail", "赤兔原生 CTI WebSocket 无法连通（" + root.getClass().getSimpleName() + ": " + safeMsg(root.getMessage()) + "）"
            );
        }
    }

    public Map<String, Object> statusSnapshot() {
        List<Map<String, Object>> seatList = new ArrayList<>();
        for (SeatSession s : sessions.values()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("seatDn", s.seatDn);
            row.put("extension", s.extension);
            row.put("role", s.monitorRole ? "monitor" : "ai");
            row.put("connected", s.connected);
            row.put("loggedIn", s.loggedIn);
            row.put("conflictHalted", s.conflictHalted);
            row.put("status", s.lastStatus);
            row.put("monitoredCount", s.monitoredTargets.size());
            row.put("activeCallId", s.lastActiveCallId);
            seatList.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("mode", mode);
        out.put("wsUrl", configuredUrl);
        out.put("lastError", lastGlobalError);
        out.put("loggedInCount", countLoggedInSessions());
        out.put("monitoredActiveCalls", monitoredCallsByAgent.size());
        out.put("sessions", seatList);
        return out;
    }

    /**
     * Find a monitored CRM seat's live CTI call from messageId=588.
     * Enforces customerPhone verification when provided (prevents hanging up a subsequent call on the same seat)
     * and never falls back across unrelated seats when seatNumber/extension was explicitly specified.
     */
    public MonitoredCall findMonitoredCall(String seatNumber, String extension, String customerPhone) {
        String s = str(seatNumber, "");
        String ext = str(extension, "");
        String cleanTarget = normalizeDigits(customerPhone);
        boolean requirePhoneCheck = cleanTarget.length() >= 7;

        if (!s.isEmpty()) {
            MonitoredCall direct = monitoredCallsByAgent.get(s);
            if (matchesMonitoredCall(direct, cleanTarget, requirePhoneCheck)) {
                return direct;
            }
            for (MonitoredCall mc : monitoredCallsByAgent.values()) {
                if (extMatches(mc.agentDn(), s) && matchesMonitoredCall(mc, cleanTarget, requirePhoneCheck)) {
                    return mc;
                }
            }
            if (ext.isEmpty()) return null;
        }
        if (!ext.isEmpty()) {
            for (MonitoredCall mc : monitoredCallsByAgent.values()) {
                if ((ext.equals(mc.monitorExtension()) || extMatches(mc.agentDn(), ext))
                        && matchesMonitoredCall(mc, cleanTarget, requirePhoneCheck)) {
                    return mc;
                }
            }
            return null;
        }
        // Only scan all monitored seats when neither seatNumber nor extension was provided
        if (requirePhoneCheck) {
            for (MonitoredCall mc : monitoredCallsByAgent.values()) {
                if (matchesMonitoredCall(mc, cleanTarget, true)) {
                    return mc;
                }
            }
        }
        return null;
    }

    private static boolean matchesMonitoredCall(MonitoredCall mc, String cleanTarget, boolean requirePhoneCheck) {
        if (mc == null || mc.callId() == null || mc.callId().isBlank()) return false;
        if (!requirePhoneCheck) return true;
        if (mc.otherDn() == null || mc.otherDn().isBlank()) return true;
        return phoneTailMatches(mc.otherDn(), cleanTarget);
    }

    // ==================== Incoming Event Dispatch (v6.0.x Section 5) ====================

    private void handleServerMessage(SeatSession sess, String rawJson) throws Exception {
        if (rawJson == null || rawJson.isBlank()) return;
        Map<String, Object> msg = objectMapper.readValue(rawJson, new TypeReference<>() {});
        int messageId = toInt(msg.get("messageId"), -1);
        switch (messageId) {
            case 3 -> {
                sess.lastPongAtMs = System.currentTimeMillis();
            }
            case 580 -> {
                sess.loggedIn = true;
                sess.conflictHalted = false;
                sess.lastStatus = sess.monitorRole ? "监控坐席已签入在线" : "AI 坐席已签入在线";
                if (sess.monitorRole && !sess.monitoredTargets.isEmpty()) {
                    List<String> targets = new ArrayList<>(sess.monitoredTargets);
                    // Dispatch off the WebSocket listener thread (P0-1)
                    scheduler.execute(() -> sess.sendStartMonitorAsync(targets));
                }
                log.info("Chitu native CTI seat {} logged in (role={})", sess.seatDn, sess.monitorRole ? "monitor" : "ai");
            }
            case 581 -> {
                sess.loggedIn = false;
                if (!sess.closedByClient && !sess.conflictHalted) {
                    sess.lastStatus = "坐席已签出 (581)";
                }
            }
            case 503 -> {
                // Inbound call ringing on dedicated AI seat -> record CTI callID for later 203/215
                String callId = str(msg.get("callID"), "");
                String ani = str(msg.get("ANI"), str(msg.get("otherDN"), ""));
                sess.recordActiveCall(callId, ani);
            }
            case 505, 506 -> {
                String callId = str(msg.get("callID"), "");
                String otherDn = str(msg.get("otherDN"), str(msg.get("DNIS"), ""));
                if (!callId.isEmpty()) {
                    sess.recordActiveCall(callId, otherDn);
                    completePendingRequest(sess, 200, otherDn, "", new NativeActionResult(
                            true, messageId, messageId == 505 ? "赤兔 CTI 已开始拨号" : "赤兔 CTI 呼叫已建立", callId
                    ));
                }
                dispatchCtiEvent(messageId, msg);
            }
            case 515 -> {
                String callId = str(msg.get("callID"), "");
                sess.clearActiveCall(callId);
                dispatchCtiEvent(messageId, msg);
            }
            case 588 -> {
                // Monitored seat status event (v6.0.x 5.19)
                String agentDn = str(msg.get("agentDN"), "");
                String monExt = str(msg.get("monitorExtension"), "");
                String callId = str(msg.get("callID"), "");
                String otherDn = str(msg.get("otherDN"), "");
                int agentState = toInt(msg.get("agentState"), 0);
                int callType = toInt(msg.get("callType"), 0);
                if (!agentDn.isEmpty()) {
                    if (!callId.isEmpty()) {
                        monitoredCallsByAgent.put(agentDn, new MonitoredCall(
                                agentDn, monExt, callId, otherDn, agentState, callType, System.currentTimeMillis()
                        ));
                    } else {
                        // Clear immediately whenever callID is empty (covers idle, wrap-up, busy, logout)
                        monitoredCallsByAgent.remove(agentDn);
                    }
                }
                dispatchCtiEvent(messageId, msg);
            }
            case 589, 519 -> {
                // Recording started (589) / stopped (519): the fileName is how a call's remote recording is learned
                dispatchCtiEvent(messageId, msg);
            }
            case 8888 -> {
                int refId = toInt(msg.get("referenceID"), -1);
                if (refId == 5) {
                    String callId = str(msg.get("callID"), sess.lastActiveCallId);
                    completePendingRequest(sess, 215, "", callId, new NativeActionResult(true, 8888, "赤兔 CTI 转接成功", callId));
                }
            }
            case 4500 -> {
                int reason = toInt(msg.get("reason"), 0);
                sess.loggedIn = false;
                sess.conflictHalted = true;
                sess.lastStatus = reason == 1
                        ? "检测到该坐席在 CRM 或其他位置登录 (4500 reason=1)，已停止自动重连避免顶号"
                        : "坐席账号被注销 (4500 reason=" + reason + ")，已停止自动重连";
                sess.failAllPending(sess.lastStatus);
                String reasonText = reason == 1
                        ? "坐席在其他位置登陆（他处登录/被顶）"
                        : reason == 2 ? "坐席账号被注销" : "未知注销原因";
                log.warn("Chitu native CTI seat {} (thisDN={}, extension={}) halted due to 4500 (reason={}：{})",
                        sess.seatDn, str(msg.get("thisDN"), sess.seatDn), str(msg.get("extension"), sess.extension),
                        reason, reasonText);
                WebSocket ws = sess.webSocket;
                sess.webSocket = null;
                sess.connected = false;
                if (ws != null) closeSocketQuietly(ws, "Conflict halted");
                dispatchCtiEvent(messageId, msg);
            }
            case 9999 -> {
                int errMsgId = toInt(msg.get("errorMessageId"), -1);
                int errCode = toInt(msg.get("errorCode"), -1);
                String errText = str(msg.get("errorMessage"), "CTI 请求失败 (errorCode=" + errCode + ")");
                if (errCode == 33 || errCode == 34) {
                    sess.loggedIn = false;
                    sess.conflictHalted = true;
                    sess.lastStatus = "分机或坐席已在 CRM 签入 (errorCode=" + errCode + ")，已停止重连避免顶号";
                    sess.failAllPending(sess.lastStatus);
                    log.warn("Chitu native CTI seat {} halted due to errorCode={}", sess.seatDn, errCode);
                    WebSocket ws = sess.webSocket;
                    sess.webSocket = null;
                    sess.connected = false;
                    if (ws != null) closeSocketQuietly(ws, "Seat already logged in");
                } else if (errMsgId > 0) {
                    completePendingRequest(sess, errMsgId, "", "", new NativeActionResult(false, errCode, errText, ""));
                }
            }
            default -> {
                // Other informational events ignored safely
            }
        }
    }

    // ==================== CTI call event listeners ====================

    /**
     * Hands {@code event} to the listeners, one listener after another on the dispatcher thread, in the order the
     * events arrived. Never throws and never waits: the WebSocket reader goes straight back to the dial / hang-up
     * protocol, and a listener that fails only logs.
     */
    private void dispatchCtiEvent(int messageId, Map<String, Object> msg) {
        if (ctiEventListeners.isEmpty()) return;
        final CtiCallEvent event;
        try {
            event = toCtiEvent(messageId, msg);
        } catch (Exception ex) {
            log.debug("Chitu CTI event {} could not be read: {}", messageId, ex.toString());
            return;
        }
        try {
            ctiEventDispatcher.execute(() -> {
                for (CtiEventListener listener : ctiEventListeners) {
                    try {
                        listener.onCtiCallEvent(event);
                    } catch (Exception ex) {
                        log.debug("Chitu CTI event {} listener failed ({}): {}", event.messageId(),
                                ex.getClass().getSimpleName(), ex.getMessage());
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The client is shutting down: nothing is left to notify
        }
    }

    /**
     * Ingest a CTI event or CDR push received over HTTP webhook and route it through the same ordered
     * listener pipeline used by the 8097 WebSocket client.
     *
     * @return {@code true} if the payload was recognized as a supported call event / CDR and dispatched
     */
    public boolean ingestWebhookPayload(Map<String, Object> msg) {
        if (msg == null || msg.isEmpty()) return false;
        int messageId = toInt(msg.get("messageId"), toInt(msg.get("messageID"), 0));
        if (messageId == 505 || messageId == 506 || messageId == 515 || messageId == 519
                || messageId == 588 || messageId == 589 || messageId == 4500) {
            dispatchCtiEvent(messageId, msg);
            return true;
        }
        // Fallback for CDR-style HTTP pushes without a supported messageId (carrying callId + recording/hangup fields).
        // A Chitu 6.0.x FreeSWITCH CDR names the call ctiCallId, the recording recordFile and says how the call ended
        // through hangupCause / endStamp / sipCode / hangupDisposition.
        String callId = callIdOf(msg);
        boolean hasCdrSignal = !recordingFileOf(mapValue(msg.get("attachDatas")), msg).isEmpty()
                || !str(msg.get("hangupCause"), "").isEmpty()
                || !str(msg.get("endStamp"), "").isEmpty()
                || !str(msg.get("sipCode"), "").isEmpty()
                || !str(msg.get("hangupDisposition"), "").isEmpty();
        if (!callId.isEmpty() && hasCdrSignal) {
            dispatchCtiEvent(515, msg);
            return true;
        }
        return false;
    }

    /** Event view of a server message; fields the message does not carry are "" or 0. */
    private CtiCallEvent toCtiEvent(int messageId, Map<String, Object> msg) {
        Map<String, Object> attach = mapValue(msg.get("attachDatas"));
        boolean monitored = messageId == 588;
        String extension = str(monitored ? msg.get("monitorExtension") : msg.get("extension"), "");
        if (monitored && extension.isEmpty()) extension = str(msg.get("extension"), "");
        String fileName = recordingFileOf(attach, msg);
        String otherDn = firstOf(msg, OTHER_DN_KEYS);
        String callId = callIdOf(msg);
        String hangupCause = str(attach.get("hangupCause"), str(msg.get("hangupCause"), ""));
        String agentDn = str(monitored ? msg.get("agentDN") : msg.get("thisDN"), str(msg.get("agent"), ""));
        int durationSec = toInt(msg.get("duration"), toInt(msg.get("second"), 0));
        if (durationSec == 0) durationSec = toInt(msg.get("billsec"), 0);
        int callType = toInt(msg.get("callType"), 0);
        if (callType == 0) callType = toInt(msg.get("ctiCallType"), 0);
        return new CtiCallEvent(
                messageId,
                str(msg.get("tenantID"), str(msg.get("tenantId"), "")),
                agentDn,
                extension,
                otherDn,
                callId,
                callType,
                hangupCause,
                fileName,
                durationSec,
                messageId == 4500 ? toInt(msg.get("reason"), 0) : toInt(msg.get("reasonCode"), 0)
        );
    }

    /** {@code attachDatas} as a map, whether the CTI sends it as a JSON object or as a JSON string. */
    private Map<String, Object> mapValue(Object raw) {
        if (raw instanceof Map<?, ?> values) {
            Map<String, Object> out = new LinkedHashMap<>();
            values.forEach((k, v) -> {
                if (k != null) out.put(String.valueOf(k), v);
            });
            return out;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(s, new TypeReference<>() {});
                return parsed != null ? parsed : Map.of();
            } catch (Exception ignored) {
            }
        }
        return Map.of();
    }

    private void completePendingRequest(
            SeatSession sess,
            int expectedMsgId,
            String otherDn,
            String callId,
            NativeActionResult result
    ) {
        String cleanOther = normalizeDigits(otherDn);
        // Pass 1: Match by callId or targetPhone for concurrent requests
        if (!cleanOther.isEmpty() || (callId != null && !callId.isBlank())) {
            Iterator<PendingRequest> it = sess.pendingRequests.iterator();
            while (it.hasNext()) {
                PendingRequest pr = it.next();
                if (pr.expectedMessageId != expectedMsgId) continue;
                boolean callMatch = callId != null && !callId.isBlank() && callId.equals(pr.targetCallId);
                boolean phoneMatch = !cleanOther.isEmpty() && phoneTailMatches(pr.targetPhone, cleanOther);
                if (callMatch || phoneMatch) {
                    it.remove();
                    pr.future.complete(result);
                    return;
                }
            }
        }
        // Pass 2: Fallback FIFO for same messageId (e.g. 9999 error without otherDN)
        Iterator<PendingRequest> it = sess.pendingRequests.iterator();
        while (it.hasNext()) {
            PendingRequest pr = it.next();
            if (pr.expectedMessageId == expectedMsgId) {
                it.remove();
                pr.future.complete(result);
                return;
            }
        }
    }

    // ==================== Lifecycle & Helpers ====================

    private void heartbeatTick() {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        for (SeatSession s : sessions.values()) {
            if (!s.connected || s.conflictHalted || s.closedByClient) continue;
            // Detect stale half-open sockets where heartbeat pong timed out
            if (s.lastPingSentAtMs > 0L && (now - s.lastPongAtMs) > PONG_TIMEOUT_MS) {
                log.warn("Chitu native CTI seat {} heartbeat pong timeout, cycling socket", s.seatDn);
                WebSocket ws = s.webSocket;
                s.webSocket = null;
                s.connected = false;
                s.loggedIn = false;
                s.lastStatus = "心跳超时，等待重连";
                if (ws != null) closeSocketQuietly(ws, "Heartbeat timeout");
                continue;
            }
            s.sendPingAsync();
        }
        long cutoff = now - 1800_000L;
        monitoredCallsByAgent.entrySet().removeIf(e -> e.getValue().updatedAtMs() < cutoff);
    }

    private void reconnectTick() {
        if (!enabled) return;
        for (SeatSession s : sessions.values()) {
            if (!s.connected && !s.conflictHalted && !s.closedByClient) {
                if (s.reconnectAttempts.incrementAndGet() <= 60) {
                    s.connectAsync();
                }
            }
        }
    }

    private SeatSession ensureDedicatedSession(String seatDn, String extension) {
        SeatSession existing = sessions.get(seatDn);
        if (existing != null) return existing;
        synchronized (lifecycleLock) {
            existing = sessions.get(seatDn);
            if (existing != null) return existing;
            if (!enabled || configuredUrl.isBlank()) return null;
            String ext = (extension != null && !extension.isBlank()) ? extractExtension(extension) : extractExtension(seatDn);
            String tenant = configuredTenant.isBlank() ? extractTenant(seatDn) : configuredTenant;
            SeatSession created = new SeatSession(seatDn, ext, configuredQueues, false, configuredUrl, tenant);
            sessions.put(seatDn, created);
            created.connectAsync();
            return created;
        }
    }

    private boolean awaitSeatReady(SeatSession sess, int maxWaitSec) {
        if (sess.loggedIn) return true;
        if (sess.conflictHalted || sess.closedByClient) return false;
        if (!sess.connected) sess.connectAsync();
        long deadline = System.currentTimeMillis() + Math.max(1, maxWaitSec) * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (sess.loggedIn) return true;
            if (sess.conflictHalted || sess.closedByClient) return false;
            try {
                Thread.sleep(50);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return sess.loggedIn;
    }

    private SeatSession findSessionByExtension(String ext) {
        String clean = ext.trim();
        for (SeatSession s : sessions.values()) {
            if (clean.equals(s.extension) || extMatches(s.seatDn, clean)) {
                return s;
            }
        }
        return null;
    }

    private void closeAllSessionsLocked() {
        for (SeatSession s : sessions.values()) {
            s.sendLogoutAndCloseAsync();
        }
        sessions.clear();
        monitoredCallsByAgent.clear();
    }

    private Set<String> resolveMonitorTargets(String rawTargets, String monitorSeatDn) {
        Set<String> set = new LinkedHashSet<>(splitList(rawTargets));
        for (SipLine line : loadEnabledChituLines()) {
            String seat = resolveLineSeatDn(line);
            if (!seat.isBlank()) set.add(seat);
        }
        set.remove(monitorSeatDn);
        return set;
    }

    private List<SipLine> loadEnabledChituLines() {
        try {
            return lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                    .eq(SipLine::getEnabled, 1)
                    .eq(SipLine::getDialMode, "chitu_ws")
                    .orderByAsc(SipLine::getId));
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * Unified seat resolution aligned with DialService & LiveCallService:
     * extra.ctiSeatNumber -> owner.seatNumber -> line.wsExt -> line.username.
     */
    private String resolveLineSeatDn(SipLine line) {
        if (line == null) return "";
        if (line.getExtraJson() != null && !line.getExtraJson().isBlank()) {
            try {
                Map<String, Object> extra = objectMapper.readValue(line.getExtraJson(), new TypeReference<>() {});
                String seat = str(extra.get("ctiSeatNumber"), "");
                if (!seat.isEmpty()) return seat;
            } catch (Exception ignored) {
            }
        }
        if (line.getOwnerUserId() != null) {
            try {
                SysUser owner = userMapper.selectById(line.getOwnerUserId());
                if (owner != null && owner.getSeatNumber() != null && !owner.getSeatNumber().isBlank()) {
                    return owner.getSeatNumber().trim();
                }
            } catch (Exception ignored) {
            }
        }
        if (line.getWsExt() != null && !line.getWsExt().isBlank()) return line.getWsExt().trim();
        return line.getUsername() == null ? "" : line.getUsername().trim();
    }

    private int countLoggedInSessions() {
        int n = 0;
        for (SeatSession s : sessions.values()) {
            if (s.loggedIn && !s.conflictHalted) n++;
        }
        return n;
    }

    private void closeSocketQuietly(WebSocket ws, String reason) {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, reason);
        } catch (Exception ignored) {
            try {
                ws.abort();
            } catch (Exception ignored2) {
            }
        }
    }

    public static String extractTenant(String dn) {
        String s = str(dn, "");
        int idx = s.indexOf('_');
        return idx > 0 ? s.substring(0, idx) : "";
    }

    public static String extractExtension(String dn) {
        String s = str(dn, "");
        int idx = s.lastIndexOf('_');
        return (idx >= 0 && idx < s.length() - 1) ? s.substring(idx + 1) : s;
    }

    private static String normalizeMode(String raw) {
        return MODE_DEDICATED_AI.equalsIgnoreCase(raw) ? MODE_DEDICATED_AI : MODE_MONITOR_HANGUP;
    }

    private static String normalizeIsHold(String raw) {
        return ("0".equals(raw) || "1".equals(raw) || "2".equals(raw)) ? raw : "2";
    }

    private static List<String> splitList(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,，;；\\s]+")) {
            String p = part.trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    private static boolean extMatches(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) return false;
        String sa = a.trim();
        String sb = b.trim();
        if (sa.equals(sb)) return true;
        int idxA = sa.lastIndexOf('_');
        int idxB = sb.lastIndexOf('_');
        if (idxA > 0 && idxB < 0 && sa.substring(idxA + 1).equals(sb)) return true;
        if (idxB > 0 && idxA < 0 && sb.substring(idxB + 1).equals(sa)) return true;
        return false;
    }

    private static String normalizeDigits(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '0' && c <= '9') sb.append(c);
        }
        return sb.toString();
    }

    private static boolean phoneTailMatches(String otherDn, String cleanTarget) {
        String a = normalizeDigits(otherDn);
        if (a.length() < 7 || cleanTarget.length() < 7) return false;
        if (a.equals(cleanTarget)) return true;
        int tail = Math.min(11, Math.min(a.length(), cleanTarget.length()));
        return tail >= 7 && a.substring(a.length() - tail).equals(cleanTarget.substring(cleanTarget.length() - tail));
    }

    /** Call id of a CTI message or CDR: the first of {@code CALL_ID_KEYS} that is set. */
    private static String callIdOf(Map<String, Object> msg) {
        return firstOf(msg, CALL_ID_KEYS);
    }

    /**
     * Recording path of a message: the first of {@code RECORDING_FILE_KEYS} set in {@code attachDatas}, else the
     * first one set at the top level of the message.
     */
    private static String recordingFileOf(Map<String, Object> attach, Map<String, Object> msg) {
        String fileName = firstOf(attach, RECORDING_FILE_KEYS);
        return fileName.isEmpty() ? firstOf(msg, RECORDING_FILE_KEYS) : fileName;
    }

    /** Trimmed value of the first of {@code keys} that is set in {@code map}; "" when none of them is. */
    private static String firstOf(Map<String, Object> map, String... keys) {
        if (map == null) return "";
        for (String key : keys) {
            String value = str(map.get(key), "");
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static boolean toBool(Object v, boolean def) {
        if (v instanceof Boolean b) return b;
        if (v == null) return def;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s)) return true;
        if ("false".equals(s) || "0".equals(s)) return false;
        return def;
    }

    private static int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private static String safeMsg(String msg) {
        if (msg == null || msg.isBlank()) return "连接拒绝或超时";
        return msg.length() > 100 ? msg.substring(0, 100) : msg;
    }
}
