package com.aicall.module.dial.service;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.ChituNativeCtiWsClient;
import com.aicall.bridge.InfraSyncService;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.crm.entity.CrmCustomer;
import com.aicall.module.crm.entity.CrmWorkReminder;
import com.aicall.module.crm.mapper.CrmCustomerMapper;
import com.aicall.module.crm.mapper.CrmWorkReminderMapper;
import com.aicall.module.dial.entity.CallRecord;
import com.aicall.module.dial.entity.CallTurn;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.CallRecordMapper;
import com.aicall.module.dial.mapper.CallTurnMapper;
import com.aicall.module.dial.mapper.DialLeadMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.aicall.module.dial.ws.CallWebSocketHandler;
import com.aicall.module.integration.service.PushIntegrationService;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class LiveCallService {
    private static final Logger log = LoggerFactory.getLogger(LiveCallService.class);
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_TRACKED_LIVE_CALLS = 120;
    private static final int MAX_CHAT_ITEMS = 200;
    private static final int MAX_SEEN_EVENT_IDS = 256;
    private static final long STALE_TALKING_SECONDS = 900L;
    private static final long STALE_RINGING_SECONDS = 60L;
    /**
     * How long after a call ended here a CTI release (515) or recording (589 / 519) event may still be matched to it
     * by extension and peer number: CTI usually reports these right around the moment the call finishes here.
     */
    private static final long CTI_ENDED_CALL_MATCH_WINDOW_SEC = 120L;
    /** Recording addresses learned from CTI events are kept a little longer than the recording sync looks back. */
    private static final long CTI_RECORDING_MEMORY_TTL_MS = 25 * 3600_000L;
    /**
     * Chitu 6.0.x hangupCause values of the「呼叫失败」family: CTI has released the call for a stated reason, so a call
     * that is still ringing here can never be answered and is ended at once.
     */
    static final Set<String> CTI_EARLY_RELEASE_CAUSES = Set.of(
            "CALL_REJECTED", "NO_ANSWER", "NO_USER_RESPONSE", "USER_BUSY", "UNALLOCATED_NUMBER",
            "NO_ROUTE_DESTINATION", "USER_NOT_REGISTERED", "TIMEOUT", "CALL_FAILED",
            "NORMAL_TEMPORARY_FAILURE", "NORMAL_UNSPECIFIED", "RECOVERY_ON_TIMER_EXPIRE");

    public static final int DEFAULT_UNANSWERED_COOLDOWN_SEC = 5;
    public static final int DEFAULT_ANSWERED_COOLDOWN_SEC = 10;

    private final Map<String, LiveCallState> liveCalls = new ConcurrentHashMap<>();
    private final Map<String, String> externalToInternalUuid = new ConcurrentHashMap<>();
    private final Map<Long, LocalDateTime> lastCallEndByOwner = new ConcurrentHashMap<>();
    private final Map<Long, LocalDateTime> lineCooldownUntil = new ConcurrentHashMap<>();
    /** callUuid -> remote recording address the CTI announced (589 / 519 / 515) for that call. */
    private final ConcurrentHashMap<String, NotedRecording> ctiRecordingUrls = new ConcurrentHashMap<>();

    private record NotedRecording(String url, long notedAtMs) {}

    private final CallRecordMapper recordMapper;
    private final CallTurnMapper turnMapper;
    private final DialLeadMapper leadMapper;
    private final DialTaskMapper taskMapper;
    private final SipLineMapper lineMapper;
    private final SysUserMapper userMapper;
    private final CrmCustomerMapper crmCustomerMapper;
    private final CrmWorkReminderMapper crmReminderMapper;
    private final PushIntegrationService pushIntegrationService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituCtiClient chituCtiClient;
    private final ChituNativeCtiWsClient chituNativeCtiWsClient;
    private final InfraSyncService infraSyncService;
    private final CallWebSocketHandler wsHandler;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private ChituNativeCtiWsClient.CtiEventListener ctiEventListener;

    public LiveCallService(
            CallRecordMapper recordMapper,
            CallTurnMapper turnMapper,
            DialLeadMapper leadMapper,
            DialTaskMapper taskMapper,
            SipLineMapper lineMapper,
            SysUserMapper userMapper,
            CrmCustomerMapper crmCustomerMapper,
            CrmWorkReminderMapper crmReminderMapper,
            PushIntegrationService pushIntegrationService,
            VoiceRuntimeClient runtimeClient,
            ChituCtiClient chituCtiClient,
            ChituNativeCtiWsClient chituNativeCtiWsClient,
            InfraSyncService infraSyncService,
            CallWebSocketHandler wsHandler,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper
    ) {
        this.recordMapper = recordMapper;
        this.turnMapper = turnMapper;
        this.leadMapper = leadMapper;
        this.taskMapper = taskMapper;
        this.lineMapper = lineMapper;
        this.userMapper = userMapper;
        this.crmCustomerMapper = crmCustomerMapper;
        this.crmReminderMapper = crmReminderMapper;
        this.pushIntegrationService = pushIntegrationService;
        this.runtimeClient = runtimeClient;
        this.chituCtiClient = chituCtiClient;
        this.chituNativeCtiWsClient = chituNativeCtiWsClient;
        this.infraSyncService = infraSyncService;
        this.wsHandler = wsHandler;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * Subscribes to the CTI call events once this service is built. The listener is registered here rather than
     * injected anywhere: the CTI WebSocket client is created below this service, so wiring it to a listener through
     * constructors would close a bean cycle.
     */
    @PostConstruct
    public void registerCtiEventListener() {
        if (ctiEventListener != null) return;
        ctiEventListener = this::onCtiCallEvent;
        chituNativeCtiWsClient.addCtiEventListener(ctiEventListener);
    }

    @PreDestroy
    public void unregisterCtiEventListener() {
        if (ctiEventListener != null) {
            chituNativeCtiWsClient.removeCtiEventListener(ctiEventListener);
            ctiEventListener = null;
        }
    }

    public static class LiveCallState {
        public String uuid;
        public Long tenantId;
        public Long ownerUserId;
        public Long taskId;
        public Long leadId;
        public Long lineId;
        public Long scriptId;
        public String direction = "outbound";
        public volatile String dialMode = "sim";
        public volatile String externalCallId = "";
        /** The callId Chitu itself assigned to the call, once a CTI event (505 / 506 / 588 / 515) reported it. */
        public volatile String ctiCallId = "";
        public volatile boolean mediaAttached = false;
        public volatile boolean ctiHangupSent = false;
        public final Set<String> externalAliases = ConcurrentHashMap.newKeySet();
        public String phone;
        public String username;
        public String companyName;
        public String taskName;
        public String scriptName;
        public volatile int intention; // 0=ringing, 2=talking, 9=ended
        public final AtomicInteger talkCount = new AtomicInteger(0);
        public final AtomicInteger turnSeq = new AtomicInteger(0);
        public volatile int turnEpoch = 1;
        public volatile String grade = "C类(很少)";
        public volatile boolean monitoring = false;
        public volatile boolean handover = false;
        public volatile boolean markedValid = false;
        public volatile String remark = "";
        public volatile String endReason = "";
        public final LocalDateTime startedAt = LocalDateTime.now();
        public volatile LocalDateTime answeredAt;
        public volatile LocalDateTime endedAt;
        public volatile LocalDateTime lastActivityAt = LocalDateTime.now();
        public final List<Map<String, Object>> chatList = new ArrayList<>();
        public final LinkedHashSet<String> seenEventIds = new LinkedHashSet<>();
    }

    /** Collapse any stored dial mode onto the three supported values; anything unknown is treated as simulation. */
    public static String normalizeDialMode(String dialMode) {
        String mode = dialMode == null ? "" : dialMode.trim();
        if ("chitu_ws".equalsIgnoreCase(mode)) return "chitu_ws";
        if ("sip_rtp".equalsIgnoreCase(mode)) return "sip_rtp";
        return "sim";
    }

    public int countActiveCallsForTask(Long taskId) {
        return (int) liveCalls.values().stream()
                .filter(c -> Objects.equals(c.taskId, taskId) && c.intention != 9)
                .count();
    }

    public int countActiveCallsForLine(Long lineId) {
        if (lineId == null) return 0;
        return (int) liveCalls.values().stream()
                .filter(c -> Objects.equals(c.lineId, lineId) && c.intention != 9)
                .count();
    }

    public int countActiveCallsForUser(AuthUser user) {
        return (int) liveCalls.values().stream()
                .filter(c -> Objects.equals(c.tenantId, user.tenantId()) && c.intention != 9)
                .filter(c -> user.isAdmin() || Objects.equals(c.ownerUserId, user.id()))
                .count();
    }

    public boolean isWithinDialInterval(Long ownerUserId, int intervalSec) {
        if (ownerUserId == null || intervalSec <= 0) return false;
        LocalDateTime lastEnd = lastCallEndByOwner.get(ownerUserId);
        if (lastEnd == null) return false;
        return Duration.between(lastEnd, LocalDateTime.now()).getSeconds() < intervalSec;
    }

    public void markLineCooldown(Long lineId, int seconds) {
        if (lineId == null || seconds <= 0) return;
        LocalDateTime until = LocalDateTime.now().plusSeconds(seconds);
        lineCooldownUntil.merge(lineId, until, (oldVal, newVal) -> oldVal.isAfter(newVal) ? oldVal : newVal);
    }

    public boolean isLineInCooldown(Long lineId) {
        return lineCooldownRemainingSec(lineId) > 0;
    }

    public long lineCooldownRemainingSec(Long lineId) {
        if (lineId == null) return 0L;
        LocalDateTime until = lineCooldownUntil.get(lineId);
        if (until == null) return 0L;
        long ms = Duration.between(LocalDateTime.now(), until).toMillis();
        if (ms <= 0L) {
            lineCooldownUntil.remove(lineId, until);
            return 0L;
        }
        return (ms + 999L) / 1000L;
    }

    public void clearLineCooldown(Long lineId) {
        if (lineId != null) {
            lineCooldownUntil.remove(lineId);
        }
    }

    public int countActiveCallsTotal(Long tenantId) {
        return (int) liveCalls.values().stream()
                .filter(c -> Objects.equals(c.tenantId, tenantId) && c.intention != 9)
                .count();
    }

    public LiveCallState findActiveByExternalCallId(String externalCallId) {
        if (externalCallId == null || externalCallId.isBlank()) return null;
        String internal = externalToInternalUuid.get(externalCallId.trim());
        if (internal == null) return null;
        LiveCallState st = liveCalls.get(internal);
        return (st != null && st.intention != 9) ? st : null;
    }

    /**
     * Fallback matcher for Chitu audiows outbound streams whose meta.call_id (FreeSWITCH call_uuid)
     * differs from the CRM /open/cti/dial callId. Matches a ringing, unattached chitu_ws outbound call
     * within 90s by (tenantId, normalized peer phone, line wsExt/username), prioritizing exact ext match.
     */
    public LiveCallState findRingingOutboundByExtAndPeer(Long tenantId, String ext, String peerPhone) {
        String cleanPeer = normalizePhoneDigits(peerPhone);
        if (cleanPeer.length() < 5) return null;
        String safeExt = ext == null ? "" : ext.trim();
        LocalDateTime now = LocalDateTime.now();

        Map<Long, SipLine> lineCache = new HashMap<>();
        record MatchedCandidate(LiveCallState state, boolean exactExt) {}
        List<MatchedCandidate> candidates = new ArrayList<>();
        for (LiveCallState st : liveCalls.values()) {
            if (tenantId != null && !Objects.equals(st.tenantId, tenantId)) continue;
            if (!"outbound".equalsIgnoreCase(st.direction)) continue;
            if (!"chitu_ws".equalsIgnoreCase(st.dialMode)) continue;
            if (st.intention != 0 || st.mediaAttached) continue; // only ringing, unattached outbound calls
            long ageSec = Duration.between(st.startedAt, now).getSeconds();
            if (ageSec < -5 || ageSec > 90) continue;
            if (!phoneMatches(st.phone, cleanPeer)) continue;

            boolean exactExt = false;
            if (!safeExt.isEmpty()) {
                if (st.lineId == null) continue;
                SipLine line = lineCache.computeIfAbsent(st.lineId, lineMapper::selectById);
                if (line == null) continue;
                if (safeExt.equals(line.getWsExt()) || safeExt.equals(line.getUsername())) {
                    exactExt = true;
                } else if (!extMatches(line.getWsExt(), safeExt) && !extMatches(line.getUsername(), safeExt)) {
                    continue;
                }
            }
            candidates.add(new MatchedCandidate(st, exactExt));
        }
        if (candidates.isEmpty()) return null;
        // Strictly prefer exact ext match over tenant_dn suffix match, then most recently started
        candidates.sort(Comparator.comparing(MatchedCandidate::exactExt).reversed()
                .thenComparing((MatchedCandidate c) -> c.state().startedAt, Comparator.reverseOrder()));
        return candidates.get(0).state();
    }

    public static boolean extMatches(String configured, String incoming) {
        String a = configured == null ? "" : configured.trim();
        String b = incoming == null ? "" : incoming.trim();
        if (a.isEmpty() || b.isEmpty()) return false;
        if (a.equals(b)) return true;
        int idxA = a.lastIndexOf('_');
        int idxB = b.lastIndexOf('_');
        if (idxA > 0 && idxB < 0 && a.substring(idxA + 1).equals(b)) return true;
        if (idxB > 0 && idxA < 0 && b.substring(idxB + 1).equals(a)) return true;
        return false;
    }

    public static String normalizePhoneDigits(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String s = raw.trim();
        int schemeIdx = s.indexOf(':');
        if (schemeIdx > 0 && s.substring(0, schemeIdx).equalsIgnoreCase("sip")) {
            s = s.substring(schemeIdx + 1);
        }
        int atIdx = s.indexOf('@');
        if (atIdx > 0) s = s.substring(0, atIdx);
        for (String sep : new String[]{"#", ";", "转", "ext", "EXT"}) {
            int sepIdx = s.indexOf(sep);
            if (sepIdx > 0) s = s.substring(0, sepIdx);
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') sb.append(ch);
        }
        return sb.toString();
    }

    private static String stripChinaPrefix(String digits) {
        String d = digits;
        if (d.startsWith("0086") && d.length() >= 11) {
            d = d.substring(4);
        } else if (d.startsWith("86") && d.length() >= 11) {
            d = d.substring(2);
        }
        if (d.startsWith("0") && d.length() >= 10) {
            d = d.substring(1);
        }
        return d;
    }

    public static boolean phoneMatches(String callPhone, String incomingRaw) {
        String a = normalizePhoneDigits(callPhone);
        String b = normalizePhoneDigits(incomingRaw);
        if (a.length() < 5 || b.length() < 5) return false;
        if (a.equals(b)) return true;
        String na = stripChinaPrefix(a);
        String nb = stripChinaPrefix(b);
        if (na.equals(nb)) return true;
        // Chinese mobile (11 digits starting with 1)
        if (na.length() == 11 && nb.length() == 11 && na.equals(nb)) return true;
        // Landline local 7-8 digit match when one side includes 2-3 digit area code (e.g. 01088881234 vs 88881234)
        String longer = na.length() >= nb.length() ? na : nb;
        String shorter = na.length() >= nb.length() ? nb : na;
        if (shorter.length() >= 7 && shorter.length() <= 8
                && longer.length() >= 9 && longer.length() <= 11
                && !(longer.length() == 11 && longer.startsWith("1"))
                && longer.endsWith(shorter)) {
            return true;
        }
        return false;
    }

    public LiveCallState registerDialingCall(
            Long tenantId,
            Long ownerUserId,
            DialTask task,
            DialLead lead,
            String scriptName,
            String callUuid
    ) {
        return registerDialingCall(tenantId, ownerUserId, task, lead, scriptName, callUuid, "outbound", "sim", "");
    }

    public LiveCallState registerDialingCall(
            Long tenantId,
            Long ownerUserId,
            DialTask task,
            DialLead lead,
            String scriptName,
            String callUuid,
            String direction
    ) {
        return registerDialingCall(tenantId, ownerUserId, task, lead, scriptName, callUuid, direction, "sim", "");
    }

    public LiveCallState registerDialingCall(
            Long tenantId,
            Long ownerUserId,
            DialTask task,
            DialLead lead,
            String scriptName,
            String callUuid,
            String direction,
            String dialMode,
            String externalCallId
    ) {
        evictOldEndedCalls();
        String normDir = "inbound".equalsIgnoreCase(direction) ? "inbound" : "outbound";
        String safeMode = normalizeDialMode(dialMode);
        String safeExt = truncate(externalCallId == null ? "" : externalCallId.trim(), 64);
        LiveCallState st = new LiveCallState();
        st.uuid = callUuid;
        st.tenantId = tenantId;
        st.ownerUserId = ownerUserId;
        st.taskId = task != null ? task.getId() : null;
        st.leadId = lead != null ? lead.getId() : null;
        st.lineId = task != null ? task.getLineId() : null;
        st.scriptId = task != null ? task.getScriptId() : null;
        st.direction = normDir;
        st.dialMode = safeMode;
        st.externalCallId = safeExt;
        st.phone = lead != null ? lead.getPhone() : "13800138000";
        st.username = (lead != null && lead.getCustomerName() != null && !lead.getCustomerName().isBlank())
                ? lead.getCustomerName() : ("inbound".equals(normDir) ? "呼入客户" : "外呼客户");
        st.companyName = extractCompany(lead != null ? lead.getVarsJson() : null);
        st.taskName = task != null ? task.getName() : ("inbound".equals(normDir) ? "呼入接待" : "即时外呼");
        st.scriptName = scriptName != null ? scriptName : "默认话术";
        st.intention = 0;
        appendChatLocked(st, Map.of("type", "divider", "text",
                nowHms() + ("inbound".equals(normDir) ? " · 客户呼入振铃，AI 自动接待准备中..." : " · 正在振铃呼叫中，等待客户接听...")));

        // Insert DB record BEFORE publishing to liveCalls map so immediate callbacks always find the row
        CallRecord rec = new CallRecord();
        rec.setTenantId(tenantId);
        rec.setCallUuid(callUuid);
        rec.setExternalCallId(safeExt);
        rec.setTaskId(st.taskId);
        rec.setLineId(st.lineId);
        rec.setOwnerUserId(ownerUserId);
        rec.setScriptId(st.scriptId);
        rec.setDirection(normDir);
        rec.setPhone(st.phone);
        rec.setCustomerName(st.username);
        rec.setStatus("ringing");
        rec.setOutcome("");
        rec.setDurationSec(0);
        rec.setRounds(0);
        rec.setGrade(st.grade);
        rec.setMarkedValid(0);
        rec.setRemark("");
        rec.setAudioPath("");
        rec.setStartedAt(st.startedAt);
        rec.setCreatedAt(LocalDateTime.now());
        recordMapper.insert(rec);
        liveCalls.put(callUuid, st);
        if (!safeExt.isEmpty()) {
            st.externalAliases.add(safeExt);
            externalToInternalUuid.put(safeExt, callUuid);
        }

        wsHandler.broadcast(tenantId, ownerUserId, Map.of(
                "type", "call.started",
                "call", toCallView(st)
        ));
        return st;
    }

    /** Binds the external id the dial step learned (SIP Call-ID, CRM callId); an id the CTI already reported wins. */
    public void bindExternalCallId(LiveCallState st, String dialMode, String externalCallId) {
        if (st == null) return;
        String safeMode = normalizeDialMode(dialMode);
        String safeExt = truncate(externalCallId == null ? "" : externalCallId.trim(), 64);
        boolean persist = false;
        synchronized (st) {
            st.dialMode = safeMode;
            // A CTI event can arrive before the dial step returns: the callId Chitu reported stays primary
            if (!safeExt.isEmpty() && st.ctiCallId.isEmpty()) {
                st.externalCallId = safeExt;
                persist = true;
            }
        }
        if (!safeExt.isEmpty()) {
            st.externalAliases.add(safeExt);
            externalToInternalUuid.put(safeExt, st.uuid);
            if (persist) {
                jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", safeExt, st.uuid);
            }
        }
    }

    /**
     * Bind an external call ID from Chitu audiows meta.call_id (FreeSWITCH call_uuid) and mark mediaAttached=true.
     * It becomes the primary externalCallId (and call_record.external_call_id), keeping any previous one routable
     * in externalAliases/externalToInternalUuid for routing & hang-up — unless the CTI events have already told us
     * the callId Chitu itself assigned (see {@link #onCtiCallEvent}): that one stays primary, because it is what
     * the Chitu query API keys on, and the FreeSWITCH id is only kept as another alias.
     */
    public void addExternalAlias(LiveCallState st, String dialMode, String aliasCallId) {
        if (st == null) return;
        String safeMode = normalizeDialMode(dialMode);
        String safeAlias = truncate(aliasCallId == null ? "" : aliasCallId.trim(), 64);
        String previousPrimary = "";
        boolean promoted = false;
        synchronized (st) {
            st.dialMode = safeMode;
            st.mediaAttached = true;
            if (!safeAlias.isEmpty() && st.ctiCallId.isEmpty()) {
                previousPrimary = st.externalCallId == null ? "" : st.externalCallId.trim();
                st.externalCallId = safeAlias;
                promoted = true;
            }
        }
        if (!previousPrimary.isEmpty() && !previousPrimary.equals(safeAlias)) {
            st.externalAliases.add(previousPrimary);
            externalToInternalUuid.put(previousPrimary, st.uuid);
        }
        if (!safeAlias.isEmpty()) {
            st.externalAliases.add(safeAlias);
            externalToInternalUuid.put(safeAlias, st.uuid);
            if (promoted) {
                jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", safeAlias, st.uuid);
            }
        }
    }

    // ==================== Chitu CTI call events (8097 WebSocket: 505 / 506 / 515 / 519 / 588 / 589) ====================

    /**
     * CTI call event, delivered by {@link ChituNativeCtiWsClient} off the WebSocket reader (never on it).
     *
     * 505 / 506 / 588 carry the callId Chitu assigned to the call; it becomes the call's primary external id, the
     * previous one staying routable as an alias. 589 / 519 / 515 carry the recording file, whose remote address is
     * kept for the call. 515 additionally ends a call that is still ringing as soon as CTI says why it failed,
     * instead of leaving it to the ringing timeout.
     */
    public void onCtiCallEvent(ChituNativeCtiWsClient.CtiCallEvent event) {
        if (event == null) return;
        try {
            switch (event.messageId()) {
                case 505, 506, 588 -> {
                    if (event.callId() == null || event.callId().isBlank()) break;
                    LiveCallState st = findCallForCtiEvent(event, false);
                    if (st != null) alignExternalCallId(st, event.callId());
                }
                case 589, 519 -> captureCtiRecording(event, findCallForCtiEvent(event, true));
                case 515 -> handleCtiCallRelease(event);
                default -> {
                    // 4500 (seat logged out elsewhere / closed) names a seat, not a call: nothing to update here
                }
            }
        } catch (Exception ex) {
            log.warn("Chitu CTI event {} could not be applied: {}", event.messageId(), ex.toString());
        }
    }

    /**
     * Live call a CTI event is about, or null. The callId the event carries is tried first against the primary and
     * alias external ids of the live calls; {@code includeEnded} also accepts a call that has just ended, since CTI
     * reports a release (515) or a recording file (589 / 519) right around the moment the call finishes here.
     * Failing that, the event's seat / extension and peer number are matched against the live calls.
     */
    private LiveCallState findCallForCtiEvent(ChituNativeCtiWsClient.CtiCallEvent event, boolean includeEnded) {
        String callId = event.callId() == null ? "" : event.callId().trim();
        if (!callId.isEmpty()) {
            LiveCallState active = findActiveByExternalCallId(callId);
            if (active != null) return active;
            if (includeEnded) {
                String internalUuid = externalToInternalUuid.get(callId);
                LiveCallState ended = internalUuid == null ? null : liveCalls.get(internalUuid);
                if (ended != null && ended.intention == 9) return ended;
            }
        }
        return findCallByCtiExtAndPeer(event.tenantId(), event.extension(), event.agentDn(), event.otherDn(), includeEnded);
    }

    /**
     * Ringing or talking call that a CTI event naming seat {@code agentDn} / {@code extension} and the peer
     * {@code otherDn} is about, or null when none is. Both SIP (sip_rtp) and Chitu WebSocket (chitu_ws) lines take
     * part; a simulated call has no CTI call behind it and is never matched.
     */
    public LiveCallState findActiveByCtiExtAndPeer(String extension, String agentDn, String otherDn) {
        return findCallByCtiExtAndPeer("", extension, agentDn, otherDn, false);
    }

    /**
     * Same match; with {@code includeEnded} a call that ended within the last two minutes is returned when no live
     * call matches. Requires seat/extension info (never matches cross-tenant by phone alone) and enforces tenantId
     * prefix agreement when the event carries a non-empty tenantId.
     */
    private LiveCallState findCallByCtiExtAndPeer(
            String eventTenantId, String extension, String agentDn, String otherDn, boolean includeEnded
    ) {
        if (normalizePhoneDigits(otherDn).length() < 5) return null;
        String eventExt = extension == null ? "" : extension.trim();
        String eventAgent = agentDn == null ? "" : agentDn.trim();
        if (eventExt.isEmpty() && eventAgent.isEmpty()) return null;
        String safeEventTenant = eventTenantId == null ? "" : eventTenantId.trim();
        LocalDateTime now = LocalDateTime.now();

        record Candidate(LiveCallState state, int rank) {}
        List<Candidate> live = new ArrayList<>();
        List<Candidate> ended = new ArrayList<>();
        for (LiveCallState st : liveCalls.values()) {
            boolean isLive = st.intention == 0 || st.intention == 2;
            boolean justEnded = st.intention == 9 && st.endedAt != null
                    && Duration.between(st.endedAt, now).getSeconds() <= CTI_ENDED_CALL_MATCH_WINDOW_SEC;
            if (!isLive && !(includeEnded && justEnded)) continue;
            if ("sim".equals(st.dialMode)) continue;
            if (!phoneMatches(st.phone, otherDn)) continue;

            String[] extSeat = resolveCtiExtAndSeatQuietly(st);
            if (extSeat == null) continue;
            if (!safeEventTenant.isEmpty()) {
                String lineTenant = extractPrefixBeforeUnderscore(extSeat[0]);
                if (lineTenant.isEmpty()) lineTenant = extractPrefixBeforeUnderscore(extSeat[1]);
                if (!lineTenant.isEmpty() && !lineTenant.equals(safeEventTenant)) continue;
            }
            int rank = ctiExtMatchRank(extSeat[0], extSeat[1], eventExt, eventAgent);
            if (rank <= 0) continue;
            (isLive ? live : ended).add(new Candidate(st, rank));
        }
        List<Candidate> pool = !live.isEmpty() ? live : ended;
        if (pool.isEmpty()) return null;
        pool.sort(Comparator.comparingInt(Candidate::rank).reversed()
                .thenComparing((Candidate c) -> c.state().startedAt, Comparator.reverseOrder()));
        return pool.get(0).state();
    }

    private static String extractPrefixBeforeUnderscore(String raw) {
        if (raw == null) return "";
        int idx = raw.indexOf('_');
        return idx > 0 ? raw.substring(0, idx).trim() : "";
    }

    /** 2 when the event's seat or extension equals the line's extension or CTI seat, 1 when only up to the tenant prefix, else 0. */
    private static int ctiExtMatchRank(String lineExt, String ctiSeat, String eventExt, String eventAgent) {
        int rank = 0;
        for (String known : new String[]{lineExt, ctiSeat}) {
            for (String incoming : new String[]{eventExt, eventAgent}) {
                if (known == null || known.isBlank() || incoming == null || incoming.isBlank()) continue;
                if (known.trim().equals(incoming.trim())) return 2;
                if (extMatches(known, incoming)) rank = Math.max(rank, 1);
            }
        }
        return rank;
    }

    private String[] resolveCtiExtAndSeatQuietly(LiveCallState st) {
        try {
            return resolveCtiExtAndSeat(st);
        } catch (Exception ex) {
            log.debug("CTI seat of call {} could not be resolved: {}", st.uuid, ex.toString());
            return null;
        }
    }

    /**
     * Makes {@code ctiCallId} — the callId Chitu reports for the call — the primary external id of {@code st}: whatever
     * was primary before (SIP Call-ID, FreeSWITCH call_uuid, CRM callId) stays routable as an alias so hang-up and
     * transfer are unaffected, {@code call_record.external_call_id} is corrected, and「正在呼叫」is refreshed.
     * Returns whether anything changed.
     */
    private boolean alignExternalCallId(LiveCallState st, String ctiCallId) {
        String safe = truncate(ctiCallId == null ? "" : ctiCallId.trim(), 64);
        if (safe.isEmpty()) return false;
        synchronized (st) {
            String current = st.externalCallId == null ? "" : st.externalCallId.trim();
            boolean changed = !safe.equals(current);
            if (changed) {
                if (!current.isEmpty()) {
                    st.externalAliases.add(current);
                    externalToInternalUuid.put(current, st.uuid);
                }
                st.externalCallId = safe;
            }
            boolean alreadyKnown = safe.equals(st.ctiCallId);
            st.ctiCallId = safe;
            if (!changed && alreadyKnown) return false;
        }
        st.externalAliases.add(safe);
        externalToInternalUuid.put(safe, st.uuid);
        jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", safe, st.uuid);
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.control", "call", toCallView(st)));
        log.info("Call {} now carries the Chitu callId {}", st.uuid, safe);
        return true;
    }

    /**
     * Remote recording address the CTI announced (589 / 519 / 515) for a call, or "" when none was received.
     * The recording sync pass falls back to it when looking the call up by its callId finds nothing.
     */
    public String getCtiRecordingUrl(String callUuid) {
        if (callUuid == null || callUuid.isBlank()) return "";
        NotedRecording noted = ctiRecordingUrls.get(callUuid);
        return noted == null ? "" : noted.url();
    }

    /**
     * Keeps the remote address of the recording whose file CTI announced. A local WAV that still exists is left in
     * place (the sync pass swaps it later); once the call has ended and there is nothing to play, the address is
     * written straight away.
     */
    private void captureCtiRecording(ChituNativeCtiWsClient.CtiCallEvent event, LiveCallState st) {
        if (st == null || event.fileName() == null || event.fileName().isBlank()) return;
        String audioUrl = chituCtiClient.buildRemoteRecordingUrl(event.fileName());
        if (audioUrl.isEmpty()) {
            log.debug("Recording file {} reported by CTI for call {} cannot be used", event.fileName(), st.uuid);
            return;
        }
        ctiRecordingUrls.put(st.uuid, new NotedRecording(audioUrl, System.currentTimeMillis()));
        if (st.intention == 9) {
            fillAudioPathIfEmpty(st.uuid, audioUrl);
        }
    }

    /** Points {@code call_record.audio_path} at {@code path} while nothing else is there to play. */
    private void fillAudioPathIfEmpty(String callUuid, String path) {
        if (callUuid == null || path == null || path.isBlank()) return;
        jdbcTemplate.update(
                "UPDATE call_record SET audio_path = ? WHERE call_uuid = ? AND (audio_path IS NULL OR audio_path = '')",
                truncate(path.trim(), 255), callUuid
        );
    }

    /**
     * 515: CTI released the call. The callId and the recording file it carries are taken over for the call, and a
     * call that is still ringing here is ended right away with the reason CTI gave.
     */
    private void handleCtiCallRelease(ChituNativeCtiWsClient.CtiCallEvent event) {
        LiveCallState st = findCallForCtiEvent(event, true);
        if (st == null) return;
        alignExternalCallId(st, event.callId());
        captureCtiRecording(event, st);

        String cause = event.hangupCause() == null ? "" : event.hangupCause().trim();
        String causeUpper = cause.toUpperCase(Locale.ROOT);
        if (st.intention == 0 && CTI_EARLY_RELEASE_CAUSES.contains(causeUpper)) {
            String zhReason = ChituCtiClient.mapHangupCauseToZh(cause);
            endRingingCallOnCtiRelease(st, zhReason.isEmpty() ? "呼叫失败" : zhReason);
        } else if (st.intention == 9 && ChituCtiClient.isUnretryableHangupCause(cause)) {
            // If runtime already timed out and scheduled a retry before 515 arrived with UNALLOCATED_NUMBER, cancel the retry
            String zhReason = ChituCtiClient.mapHangupCauseToZh(cause);
            if (!zhReason.isEmpty()) {
                jdbcTemplate.update(
                        "UPDATE call_record SET outcome = ? WHERE call_uuid = ? AND answered_at IS NULL",
                        truncate(zhReason, 128), st.uuid
                );
            }
            if (st.leadId != null) {
                int cancelled = jdbcTemplate.update(
                        "UPDATE dial_lead SET status = 'done', next_retry_at = NULL, updated_at = ? "
                                + "WHERE id = ? AND status = 'pending' AND next_retry_at IS NOT NULL",
                        LocalDateTime.now(), st.leadId
                );
                if (cancelled > 0 && st.taskId != null) {
                    jdbcTemplate.update(
                            "UPDATE dial_task SET done_count = done_count + 1, updated_at = ? WHERE id = ?",
                            LocalDateTime.now(), st.taskId
                    );
                }
            }
        }
    }

    /**
     * Ends a call that is still ringing although CTI has released it: the voice runtime is asked to hang up its
     * session and the call is finalized with the reason CTI gave, instead of waiting for the ringing timeout.
     */
    private void endRingingCallOnCtiRelease(LiveCallState st, String zhReason) {
        synchronized (st) {
            if (st.intention != 0) return;
            // The telephony leg is already gone: no CTI 203 hang-up is to be sent for this call afterwards
            st.ctiHangupSent = true;
        }
        CompletableFuture.runAsync(() -> {
            try {
                Map<String, Object> res = runtimeClient.controlLiveCall(st.uuid, Map.of("action", "hangup"));
                if (res != null && res.get("audioPath") != null) {
                    fillAudioPathIfEmpty(st.uuid, String.valueOf(res.get("audioPath")));
                }
            } catch (Exception ex) {
                log.debug("Runtime hangup after CTI release skipped for {}: {}", st.uuid, ex.getMessage());
            }
        });
        log.info("Call {} was released by CTI while ringing: {}", st.uuid, zhReason);
        finalizeCall(st, zhReason, st.grade);
    }

    public void markMediaAttached(LiveCallState st) {
        if (st != null) {
            st.mediaAttached = true;
        }
    }

    /**
     * Handle asynchronous real-time events pushed from Python voice-runtime (/internal/v1/callbacks/events).
     */
    public void handleRuntimeEvent(String type, Map<String, Object> event) {
        String uuid = event.get("callUuid") == null ? "" : String.valueOf(event.get("callUuid"));
        if (uuid.isEmpty()) return;
        LiveCallState st = liveCalls.get(uuid);
        if (st == null) {
            String mapped = externalToInternalUuid.get(uuid);
            if (mapped != null) st = liveCalls.get(mapped);
        }
        if (st == null) return;
        final String internalUuid = st.uuid;
        String eventId = event.get("eventId") == null ? "" : String.valueOf(event.get("eventId"));

        switch (type) {
            case "call.answered" -> {
                LocalDateTime answeredNow;
                Map<String, Object> viewSnapshot;
                String eventExtId = truncate(event.get("externalCallId") == null ? "" : String.valueOf(event.get("externalCallId")).trim(), 64);
                String persistExtId = "";
                synchronized (st) {
                    if (isDuplicateEventLocked(st, eventId)) return;
                    if (st.intention != 0) return;
                    st.intention = 2;
                    answeredNow = LocalDateTime.now();
                    st.answeredAt = answeredNow;
                    st.lastActivityAt = answeredNow;
                    if (!eventExtId.isEmpty() && !eventExtId.equals(internalUuid)
                            && (st.externalCallId == null || st.externalCallId.isBlank())) {
                        st.externalCallId = eventExtId;
                        persistExtId = eventExtId;
                    }
                    String entryName = String.valueOf(event.getOrDefault("nodeName", "开场白"));
                    appendChatLocked(st, Map.of("type", "divider", "text", nowHms() + " · 客户已接通，进入「" + entryName + "」"));
                    viewSnapshot = toCallViewLocked(st);
                }

                jdbcTemplate.update(
                        "UPDATE call_record SET status = 'talking', answered_at = ? WHERE call_uuid = ? AND status = 'ringing'",
                        answeredNow, internalUuid
                );
                if (!persistExtId.isEmpty()) {
                    st.externalAliases.add(persistExtId);
                    externalToInternalUuid.put(persistExtId, internalUuid);
                    jdbcTemplate.update(
                            "UPDATE call_record SET external_call_id = ? WHERE call_uuid = ? AND (external_call_id IS NULL OR external_call_id = '')",
                            persistExtId, internalUuid
                    );
                }
                if (st.taskId != null) {
                    jdbcTemplate.update(
                            "UPDATE dial_task SET connected_count = connected_count + 1, updated_at = ? WHERE id = ?",
                            answeredNow, st.taskId
                    );
                }
                wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of(
                        "type", "call.answered",
                        "call", viewSnapshot
                ));
            }
            case "call.turn" -> {
                String role = String.valueOf(event.getOrDefault("role", "ai"));
                String text = String.valueOf(event.getOrDefault("text", ""));
                String nodeName = String.valueOf(event.getOrDefault("nodeName", ""));
                String tag = String.valueOf(event.getOrDefault("tag", ""));
                Integer audioStartMs = nonNegativeInt(event.get("audioStartMs"));
                Integer audioEndMs = nonNegativeInt(event.get("audioEndMs"));
                if (audioStartMs == null || audioEndMs == null || audioEndMs <= audioStartMs) {
                    audioStartMs = null;
                    audioEndMs = null;
                }

                Map<String, Object> msg = new LinkedHashMap<>();
                msg.put("role", role);
                msg.put("text", text);
                msg.put("time", nowHms());
                msg.put("node", nodeName);
                msg.put("hasAudio", !"agent".equals(role));
                msg.put("isLlm", Boolean.TRUE.equals(event.get("isLlm")));
                if (!tag.isEmpty()) msg.put("tag", tag);

                int seq;
                int epoch;
                int rounds;
                String gradeNow;
                int durSec;
                Map<String, Object> viewSnapshot;
                synchronized (st) {
                    if (isDuplicateEventLocked(st, eventId)) return;
                    if (st.intention == 9) return;
                    epoch = toInt(event.get("turnEpoch"), st.turnEpoch);
                    st.turnEpoch = Math.max(st.turnEpoch, epoch);
                    if (event.get("grade") != null && !String.valueOf(event.get("grade")).isBlank()) {
                        st.grade = truncate(String.valueOf(event.get("grade")), 32);
                    }
                    if ("customer".equals(role)) {
                        st.talkCount.incrementAndGet();
                    }
                    st.lastActivityAt = LocalDateTime.now();
                    appendChatLocked(st, msg);
                    seq = st.turnSeq.incrementAndGet();
                    rounds = st.talkCount.get();
                    gradeNow = st.grade;
                    durSec = calcDurationSec(st);
                    viewSnapshot = toCallViewLocked(st);
                }

                persistTurn(internalUuid, seq, epoch, role, text,
                        toLong(event.get("nodeId")), nodeName, event.get("decisionTrace"), audioStartMs, audioEndMs);

                jdbcTemplate.update(
                        "UPDATE call_record SET rounds = ?, grade = ?, duration_sec = ? WHERE call_uuid = ? AND status <> 'ended'",
                        rounds, gradeNow, durSec, internalUuid
                );

                wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of(
                        "type", "call.turn",
                        "callUuid", internalUuid,
                        "message", msg,
                        "call", viewSnapshot
                ));
            }
            case "call.ended" -> {
                String reason = String.valueOf(event.getOrDefault("endReason", "通话结束"));
                String grade = event.get("grade") == null ? st.grade : String.valueOf(event.get("grade"));
                String audioPath = event.get("audioPath") == null ? "" : String.valueOf(event.get("audioPath"));
                int goodbyeMs = Math.max(0, Math.min(10000, toInt(event.get("goodbyeDurationMs"), 0)));
                finalizeCall(st, reason, grade, audioPath);
                // If AI initiated hangup on a real Chitu WS line (and peer hasn't already sent bye),
                // release the real telephony leg via Chitu Native CTI 203 after goodbye audio finishes.
                boolean peerAlreadyClosed = reason.contains("媒体流正常挂机") || reason.contains("媒体流异常断开");
                if ("chitu_ws".equals(st.dialMode) && !peerAlreadyClosed) {
                    int delayMs = goodbyeMs > 0 ? Math.min(10000, goodbyeMs + 500) : 400;
                    tryChituCtiHangupAsync(st, delayMs);
                }
            }
            default -> {}
        }
    }

    public Map<String, Object> getLiveSnapshot(AuthUser user) {
        List<LiveCallState> visible = liveCalls.values().stream()
                .filter(c -> Objects.equals(c.tenantId, user.tenantId()))
                .filter(c -> user.isAdmin() || Objects.equals(c.ownerUserId, user.id()))
                .sorted(Comparator
                        .comparingInt((LiveCallState c) -> c.intention == 2 ? 0 : c.intention == 0 ? 1 : 2)
                        .thenComparing((LiveCallState c) -> c.startedAt, Comparator.reverseOrder()))
                .toList();

        LambdaQueryWrapper<DialTask> taskQw = new LambdaQueryWrapper<DialTask>()
                .eq(DialTask::getTenantId, user.tenantId());
        if (!user.isAdmin()) {
            taskQw.eq(DialTask::getOwnerUserId, user.id());
        }
        List<DialTask> tasks = taskMapper.selectList(taskQw);
        long runningTasks = tasks.stream().filter(t -> "running".equals(t.getStatus())).count();
        long waitCount;
        if (user.isAdmin()) {
            waitCount = leadMapper.selectCount(new LambdaQueryWrapper<DialLead>()
                    .eq(DialLead::getTenantId, user.tenantId())
                    .eq(DialLead::getStatus, "pending"));
        } else {
            List<Long> ownedTaskIds = tasks.stream().map(DialTask::getId).toList();
            waitCount = ownedTaskIds.isEmpty() ? 0L : leadMapper.selectCount(new LambdaQueryWrapper<DialLead>()
                    .eq(DialLead::getTenantId, user.tenantId())
                    .in(DialLead::getTaskId, ownedTaskIds)
                    .eq(DialLead::getStatus, "pending"));
        }

        List<SipLine> enabledLines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getTenantId, user.tenantId())
                .eq(SipLine::getEnabled, 1));
        int aiCapacity = enabledLines.stream()
                .mapToInt(l -> l.getConcurrencyLimit() == null ? 1 : l.getConcurrencyLimit())
                .sum();
        // Only a real dial mode reaches the PSTN; sim lines never leave the platform, so they cannot count as online
        List<SipLine> realLines = enabledLines.stream()
                .filter(l -> !"sim".equals(normalizeDialMode(l.getDialMode())))
                .toList();
        String sipExt = firstLineExt(realLines.isEmpty() ? enabledLines : realLines);

        long callingCount = visible.stream().filter(c -> c.intention != 9).count();
        long talkingCount = visible.stream().filter(c -> c.intention == 2).count();
        int totalDone = tasks.stream().mapToInt(t -> t.getDoneCount() == null ? 0 : t.getDoneCount()).sum();
        int totalConn = tasks.stream().mapToInt(t -> t.getConnectedCount() == null ? 0 : t.getConnectedCount()).sum();
        double connectRate = totalDone > 0
                ? Math.round((totalConn * 1000.0) / Math.max(1, totalDone)) / 10.0
                : (visible.isEmpty() ? 0.0 : Math.round((talkingCount * 1000.0) / Math.max(1, visible.size())) / 10.0);

        Map<String, Object> overview = new LinkedHashMap<>();
        overview.put("waitCount", waitCount);
        overview.put("callingCount", callingCount);
        overview.put("talkingCount", talkingCount);
        overview.put("connectRate", Math.min(100.0, connectRate));
        overview.put("aiNum", Math.max(1, aiCapacity));
        overview.put("taskNum", runningTasks);
        overview.put("sipOnline", !realLines.isEmpty());
        overview.put("sipExt", sipExt);
        overview.put("lines", enabledLines.stream().map(this::toLineOption).toList());
        overview.put("wsClients", wsHandler.activeClientCount(user.tenantId(), user.id(), user.isAdmin()));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("overview", overview);
        out.put("calls", visible.stream().map(this::toCallView).toList());
        return out;
    }

    private static String firstLineExt(List<SipLine> lines) {
        return lines.stream()
                .map(l -> l.getWsExt() != null && !l.getWsExt().isBlank() ? l.getWsExt() : l.getUsername())
                .filter(s -> s != null && !s.isBlank())
                .findFirst().orElse("8001");
    }

    /** Line summary exposed to「正在呼叫」so the quick-dial dialog can pick a line and show its dial mode. */
    private Map<String, Object> toLineOption(SipLine l) {
        String dialMode = normalizeDialMode(l.getDialMode());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("name", l.getName());
        m.put("dialMode", dialMode);
        // A SIP registration carries a single call, whatever the configured limit says
        m.put("concurrencyLimit", "sip_rtp".equals(dialMode) ? 1
                : (l.getConcurrencyLimit() == null ? 1 : l.getConcurrencyLimit()));
        return m;
    }

    public Map<String, Object> setMonitor(AuthUser user, String callUuid, boolean enabled) {
        LiveCallState st = requireCallAccess(user, callUuid);
        if (st.intention != 2) throw new BizException(422, "仅正在通话中的会话支持监听");
        runtimeClient.controlLiveCall(callUuid, Map.of("action", enabled ? "monitor" : "unmonitor"));
        Map<String, Object> view;
        synchronized (st) {
            if (st.intention != 2) throw new BizException(409, "当前通话已结束");
            st.monitoring = enabled;
            st.lastActivityAt = LocalDateTime.now();
            view = toCallViewLocked(st);
        }
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.control", "call", view));
        return view;
    }

    public Map<String, Object> setHandover(AuthUser user, String callUuid, boolean enabled) {
        LiveCallState st = requireCallAccess(user, callUuid);
        if (st.intention != 2) throw new BizException(422, "仅正在通话中的会话支持人工接管");
        runtimeClient.controlLiveCall(callUuid, Map.of("action", enabled ? "handover" : "resume_ai"));
        ChituCtiClient.ActionResult ctiRes = null;
        if (enabled && "chitu_ws".equals(st.dialMode)) {
            ctiRes = tryChituCtiTransfer(st, user);
        }
        String ctiTransferNote = "";
        if (ctiRes != null) {
            if (ctiRes.accepted()) {
                ctiTransferNote = "赤兔 CTI 转接已受理";
            } else if (ctiRes.code() != 0) {
                ctiTransferNote = "赤兔 CTI 转接未受理（" + truncate(ctiRes.message(), 48) + "）";
            }
        }
        Map<String, Object> view;
        synchronized (st) {
            if (st.intention != 2) {
                return toCallViewLocked(st);
            }
            st.handover = enabled;
            st.lastActivityAt = LocalDateTime.now();
            if (enabled) {
                st.monitoring = false;
                String baseText = nowHms() + " · 人工坐席（" + user.displayName() + "）已接管，AI 已静音";
                appendChatLocked(st, Map.of("type", "divider", "text", ctiTransferNote.isEmpty() ? baseText : baseText + " · " + ctiTransferNote));
            } else {
                appendChatLocked(st, Map.of("type", "divider", "text", nowHms() + " · 已交还 AI 语音助手继续跟进"));
            }
            view = toCallViewLocked(st);
        }
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.control", "call", view));

        // Honor cti.hangupAfterTransfer + hangupDelaySec after successful real CTI transfer
        if (ctiRes != null && ctiRes.accepted() && chituCtiClient.isHangupAfterTransferEnabled()) {
            int delaySec = chituCtiClient.getHangupDelaySec();
            CompletableFuture.delayedExecutor(delaySec, TimeUnit.SECONDS).execute(() -> {
                if (st.intention != 9) {
                    String audioPath = "";
                    try {
                        Map<String, Object> res = runtimeClient.controlLiveCall(st.uuid, Map.of("action", "hangup"));
                        if (res != null && res.get("audioPath") != null) {
                            audioPath = String.valueOf(res.get("audioPath"));
                        }
                    } catch (Exception ignored) {
                    }
                    finalizeCall(st, "转接人工坐席后挂断本腿", st.grade, audioPath);
                    // Only hang up the voice-runtime AI leg after transfer; do NOT fire CTI 203 in monitor_hangup mode
                    // because 203 would release the CRM seat call that was just transferred to a human!
                }
            });
        }
        return view;
    }

    private String[] resolveCtiExtAndSeat(LiveCallState st) {
        SipLine line = st.lineId != null ? lineMapper.selectById(st.lineId) : null;
        String ext = "";
        String seat = "";
        if (line != null) {
            ext = (line.getWsExt() != null && !line.getWsExt().isBlank())
                    ? line.getWsExt().trim()
                    : (line.getUsername() == null ? "" : line.getUsername().trim());
            Map<String, Object> extra = infraSyncService.parseLineExtra(line.getExtraJson());
            seat = String.valueOf(extra.getOrDefault("ctiSeatNumber", "")).trim();
            if (seat.isEmpty() && line.getOwnerUserId() != null) {
                SysUser owner = userMapper.selectById(line.getOwnerUserId());
                if (owner != null && owner.getSeatNumber() != null && !owner.getSeatNumber().isBlank()) {
                    seat = owner.getSeatNumber().trim();
                }
            }
        } else if (st.ownerUserId != null) {
            SysUser owner = userMapper.selectById(st.ownerUserId);
            if (owner != null && owner.getSeatNumber() != null && !owner.getSeatNumber().isBlank()) {
                ext = owner.getSeatNumber().trim();
                seat = ext;
            }
        }
        if (seat.isEmpty()) seat = ext;
        return new String[]{ext, seat};
    }

    private ChituCtiClient.ActionResult tryChituCtiTransfer(LiveCallState st, AuthUser operator) {
        try {
            String[] pair = resolveCtiExtAndSeat(st);
            String ext = pair[0];
            String seat = pair[1];
            if (ext.isEmpty()) return null;

            SysUser opUser = operator != null ? userMapper.selectById(operator.id()) : null;
            String target = (opUser != null && opUser.getSeatNumber() != null && !opUser.getSeatNumber().isBlank())
                    ? opUser.getSeatNumber().trim()
                    : "";
            return chituCtiClient.transfer(ext, seat, target, st.externalCallId, st.phone);
        } catch (Exception ex) {
            log.debug("Optional Chitu CTI transfer skipped for {}: {}", st.uuid, ex.getClass().getSimpleName());
            return null;
        }
    }

    private void tryChituCtiHangupAsync(LiveCallState st, int delayMs) {
        if (st == null || !"chitu_ws".equals(st.dialMode)) return;
        synchronized (st) {
            if (st.ctiHangupSent) return;
            st.ctiHangupSent = true;
        }
        Runnable task = () -> {
            try {
                String[] pair = resolveCtiExtAndSeat(st);
                if (pair[0].isEmpty() && pair[1].isEmpty()) return;
                ChituCtiClient.ActionResult res = chituCtiClient.hangup(pair[0], pair[1], st.externalCallId, st.phone);
                if (res.accepted()) {
                    log.info("Chitu native CTI hangup accepted for {}: {}", st.uuid, res.message());
                } else if (res.code() != 0) {
                    log.debug("Chitu native CTI hangup skipped/unaccepted for {}: {}", st.uuid, res.message());
                }
            } catch (Exception ex) {
                log.debug("Optional Chitu CTI hangup error for {}: {}", st.uuid, ex.getClass().getSimpleName());
            }
        };
        if (delayMs > 0) {
            CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS).execute(task);
        } else {
            CompletableFuture.runAsync(task);
        }
    }

    public Map<String, Object> agentSay(AuthUser user, String callUuid, String text) {
        LiveCallState st = requireCallAccess(user, callUuid);
        if (st.intention != 2 || !st.handover) {
            throw new BizException(422, "请先点击「接管」后再发送人工回复");
        }
        String clean = text == null ? "" : text.trim();
        if (clean.isEmpty() || clean.length() > 500) {
            throw new BizException(422, "人工回复内容不能为空且不超过 500 字");
        }
        Map<String, Object> agentSayRes = null;
        try {
            agentSayRes = runtimeClient.controlLiveCall(callUuid, Map.of("action", "agent_say", "text", clean));
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            log.debug("Runtime agent_say for {} returned no audio span: {}", callUuid, e.toString());
        }
        Integer audioStartMs = null;
        Integer audioEndMs = null;
        if (agentSayRes != null) {
            audioStartMs = nonNegativeInt(agentSayRes.get("audioStartMs"));
            audioEndMs = nonNegativeInt(agentSayRes.get("audioEndMs"));
            if (audioStartMs == null || audioEndMs == null || audioEndMs <= audioStartMs) {
                audioStartMs = null;
                audioEndMs = null;
            }
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "agent");
        msg.put("text", clean);
        msg.put("time", nowHms());
        msg.put("node", "人工坐席 · " + user.displayName());
        msg.put("hasAudio", false);
        msg.put("isLlm", false);

        int seq;
        int epoch;
        Map<String, Object> view;
        synchronized (st) {
            if (st.intention != 2 || !st.handover) {
                throw new BizException(409, "通话状态已变更，无法发送人工回复");
            }
            st.lastActivityAt = LocalDateTime.now();
            appendChatLocked(st, msg);
            seq = st.turnSeq.incrementAndGet();
            epoch = st.turnEpoch;
            view = toCallViewLocked(st);
        }
        persistTurn(callUuid, seq, epoch, "agent", clean, null, "人工接管", null, audioStartMs, audioEndMs);
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of(
                "type", "call.turn",
                "callUuid", callUuid,
                "message", msg,
                "call", view
        ));
        return view;
    }

    public Map<String, Object> customerSay(AuthUser user, String callUuid, String text) {
        LiveCallState st = requireCallAccess(user, callUuid);
        if (st.intention != 2) {
            throw new BizException(422, "当前通话未接通或已结束");
        }
        // On a real line the customer's words come from the telephony leg; injected text would desync
        // the live transcript and recording from what the caller actually hears.
        if (!"sim".equals(st.dialMode)) {
            throw new BizException(422, "实线通话的客户语音来自线路本身，不支持模拟客户应答");
        }
        String clean = text == null ? "" : text.trim();
        if (clean.length() > 500) {
            throw new BizException(422, "输入内容不能超过 500 字");
        }
        Map<String, Object> runtimeRes = runtimeClient.controlLiveCall(callUuid, Map.of(
                "action", "customer_say",
                "text", clean
        ));
        Map<String, Object> out = new LinkedHashMap<>(toCallView(st));
        out.put("runtimeResult", runtimeRes);
        return out;
    }

    public void syncMarkedValidInMemory(String callUuid, boolean valid) {
        LiveCallState st = liveCalls.get(callUuid);
        if (st != null) {
            synchronized (st) {
                st.markedValid = valid;
            }
        }
    }

    public Map<String, Object> markValid(AuthUser user, String callUuid, boolean valid) {
        LiveCallState st = requireCallAccess(user, callUuid);
        Map<String, Object> view;
        synchronized (st) {
            st.markedValid = valid;
            view = toCallViewLocked(st);
        }
        jdbcTemplate.update("UPDATE call_record SET marked_valid = ? WHERE call_uuid = ?", valid ? 1 : 0, callUuid);
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.control", "call", view));
        return view;
    }

    public Map<String, Object> saveRemark(AuthUser user, String callUuid, String remark) {
        LiveCallState st = requireCallAccess(user, callUuid);
        String clean = remark == null ? "" : remark.trim();
        if (clean.length() > 500) throw new BizException(422, "备注长度不能超过 500 字");
        Map<String, Object> view;
        synchronized (st) {
            st.remark = clean;
            view = toCallViewLocked(st);
        }
        jdbcTemplate.update("UPDATE call_record SET remark = ? WHERE call_uuid = ?", clean, callUuid);
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.control", "call", view));
        return view;
    }

    public Map<String, Object> hangup(AuthUser user, String callUuid) {
        LiveCallState st = requireCallAccess(user, callUuid);
        if (st.intention == 9) return toCallView(st);
        String audioPath = "";
        try {
            Map<String, Object> res = runtimeClient.controlLiveCall(callUuid, Map.of("action", "hangup"));
            if (res != null && res.get("audioPath") != null) {
                audioPath = String.valueOf(res.get("audioPath"));
            }
        } catch (Exception e) {
            log.debug("Runtime hangup fallback for {}: {}", callUuid, e.getMessage());
        }
        finalizeCall(st, "坐席手动挂断", st.grade, audioPath);
        tryChituCtiHangupAsync(st, 0);
        return toCallView(st);
    }

    /**
     * Abort a dial attempt that failed before reaching voice-runtime: marks call_record ended
     * WITHOUT marking dial_lead done or incrementing dial_task.done_count.
     */
    public void abortFailedDial(LiveCallState st, String reason) {
        String safeReason = truncate(reason == null ? "拨号失败" : reason, 128);
        LocalDateTime now;
        Map<String, Object> view;
        synchronized (st) {
            if (st.intention == 9) return;
            st.intention = 9;
            st.monitoring = false;
            st.handover = false;
            st.endReason = safeReason;
            now = LocalDateTime.now();
            st.endedAt = now;
            st.lastActivityAt = now;
            appendChatLocked(st, Map.of("type", "divider", "text", nowHms() + " · 外呼中止（" + safeReason + "）"));
            view = toCallViewLocked(st);
        }
        externalToInternalUuid.values().removeIf(v -> v.equals(st.uuid));
        if (st.lineId != null && !"sim".equals(st.dialMode)) {
            markLineCooldown(st.lineId, DEFAULT_UNANSWERED_COOLDOWN_SEC);
        }
        jdbcTemplate.update(
                "UPDATE call_record SET status = 'ended', outcome = ?, duration_sec = 0, ended_at = ? WHERE call_uuid = ?",
                safeReason, now, st.uuid
        );
        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of("type", "call.ended", "call", view));
    }

    public void finalizeCall(LiveCallState st, String reason, String grade) {
        finalizeCall(st, reason, grade, "");
    }

    public void finalizeCall(LiveCallState st, String reason, String grade, String audioPath) {
        String safeReason = truncate(reason == null || reason.isBlank() ? "通话结束" : reason, 128);
        // With no local WAV to point at, the remote recording CTI already announced for the call is used straight away
        String rawAudioPath = audioPath == null || audioPath.isBlank() ? getCtiRecordingUrl(st.uuid) : audioPath.trim();
        String safeAudioPath = truncate(rawAudioPath, 255);
        LocalDateTime endedNow = null;
        String finalGrade = "";
        int durSec = 0;
        int rounds = 0;
        Map<String, Object> view = null;
        boolean alreadyEnded = false;
        synchronized (st) {
            if (st.intention == 9) {
                alreadyEnded = true;
            } else {
                st.intention = 9;
                st.monitoring = false;
                st.handover = false;
                st.endReason = safeReason;
                if (grade != null && !grade.isBlank()) st.grade = truncate(grade, 32);
                endedNow = LocalDateTime.now();
                st.endedAt = endedNow;
                st.lastActivityAt = endedNow;
                appendChatLocked(st, Map.of("type", "divider", "text", nowHms() + " · 通话已结束（" + safeReason + "）"));
                finalGrade = st.grade;
                durSec = calcDurationSec(st);
                rounds = st.talkCount.get();
                view = toCallViewLocked(st);
            }
        }
        if (alreadyEnded) {
            if (!safeAudioPath.isEmpty()) {
                jdbcTemplate.update(
                        "UPDATE call_record SET audio_path = ? WHERE call_uuid = ? AND (audio_path IS NULL OR audio_path = '')",
                        safeAudioPath, st.uuid
                );
            }
            return;
        }
        if (st.ownerUserId != null && st.answeredAt != null) {
            lastCallEndByOwner.put(st.ownerUserId, endedNow);
        }
        if (st.lineId != null && !"sim".equals(st.dialMode)) {
            int cooldownSec = st.answeredAt != null ? DEFAULT_ANSWERED_COOLDOWN_SEC : DEFAULT_UNANSWERED_COOLDOWN_SEC;
            markLineCooldown(st.lineId, cooldownSec);
        }

        String safeExtId = truncate(st.externalCallId == null ? "" : st.externalCallId.trim(), 64);
        jdbcTemplate.update(
                "UPDATE call_record SET status = 'ended', outcome = ?, duration_sec = ?, rounds = ?, grade = ?, "
                        + "external_call_id = CASE WHEN ? <> '' THEN ? ELSE external_call_id END, "
                        + "audio_path = CASE WHEN ? <> '' THEN ? ELSE audio_path END, ended_at = ? WHERE call_uuid = ?",
                safeReason, durSec, rounds, finalGrade, safeExtId, safeExtId, safeAudioPath, safeAudioPath, endedNow, st.uuid
        );
        // A CTI event may have aligned the Chitu callId while the call was being finalized: it wins over the id above
        String alignedCtiCallId = st.ctiCallId == null ? "" : st.ctiCallId;
        if (!alignedCtiCallId.isEmpty() && !alignedCtiCallId.equals(safeExtId)) {
            jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", alignedCtiCallId, st.uuid);
        }

        boolean shouldIncrementTaskDone = false;
        if (st.leadId != null) {
            boolean scheduledRetry = tryScheduleUnansweredRetry(st, safeReason, durSec, endedNow);
            if (!scheduledRetry) {
                int updatedLead = jdbcTemplate.update(
                        "UPDATE dial_lead SET status = 'done', next_retry_at = NULL, updated_at = ? WHERE id = ? AND status = 'calling'",
                        endedNow, st.leadId
                );
                shouldIncrementTaskDone = updatedLead > 0;
            }
        } else if (st.taskId != null) {
            shouldIncrementTaskDone = true;
        }

        if (st.taskId != null && shouldIncrementTaskDone) {
            int abInc = (finalGrade != null && (finalGrade.startsWith("A") || finalGrade.startsWith("B"))) ? 1 : 0;
            jdbcTemplate.update(
                    "UPDATE dial_task SET done_count = done_count + 1, intent_ab_count = intent_ab_count + ?, updated_at = ? WHERE id = ?",
                    abInc, endedNow, st.taskId
            );
        }

        wsHandler.broadcast(st.tenantId, st.ownerUserId, Map.of(
                "type", "call.ended",
                "call", view
        ));

        // S4 Post-Call Closed Loop 1: Auto-convert high-intent (A/B) or marked-valid callers into CRM
        try {
            autoSyncCustomerToCrm(st, finalGrade, endedNow);
        } catch (Exception e) {
            log.warn("Post-call CRM sync failed for {}: {}", st.uuid, e.getMessage());
        }

        // S4 Post-Call Closed Loop 2: Trigger configured Webhook / WeCom notifications asynchronously
        // Canonical schema shared with test webhook sample payload
        long dialEpochMs = st.startedAt != null ? st.startedAt.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() : System.currentTimeMillis();
        long connEpochMs = st.answeredAt != null ? st.answeredAt.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli() : 0L;
        long hangupEpochMs = endedNow.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        Map<String, Object> hookPayload = new LinkedHashMap<>();
        hookPayload.put("action", "USER_PHONE_FINISH_NOTIFY");
        hookPayload.put("uuid", st.uuid);
        hookPayload.put("callUuid", st.uuid);
        hookPayload.put("direction", st.direction);
        hookPayload.put("userId", st.ownerUserId);
        hookPayload.put("phone", st.phone);
        hookPayload.put("name", st.username);
        hookPayload.put("customerName", st.username);
        hookPayload.put("scriptName", st.scriptName);
        hookPayload.put("taskName", st.taskName);
        hookPayload.put("intention", 9);
        hookPayload.put("grade", finalGrade);
        hookPayload.put("dialtime", dialEpochMs);
        hookPayload.put("connectedTime", connEpochMs);
        hookPayload.put("hanguptime", hangupEpochMs);
        hookPayload.put("conversationtime", durSec);
        hookPayload.put("durationSec", durSec);
        hookPayload.put("talkRoundCount", rounds);
        hookPayload.put("rounds", rounds);
        hookPayload.put("markedValid", st.markedValid);
        hookPayload.put("remark", st.remark);
        hookPayload.put("endReason", safeReason);
        hookPayload.put("hangupParty", safeReason.contains("人工") || safeReason.contains("系统") ? "caller" : "callee");
        hookPayload.put("chatList", view.get("chatList"));
        hookPayload.put("endedAt", endedNow.toString());
        pushIntegrationService.dispatchPostCallAsync(
                st.tenantId, st.ownerUserId, hookPayload, st.answeredAt != null, finalGrade
        );
    }

    private boolean tryScheduleUnansweredRetry(LiveCallState st, String reason, int durSec, LocalDateTime endedNow) {
        if (st.leadId == null || st.taskId == null) return false;
        if (st.answeredAt != null || st.talkCount.get() > 0) return false;
        String lower = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        if (lower.contains("黑名单") || lower.contains("坐席手动挂断") || lower.contains("空号") || lower.contains("unallocated")) {
            return false;
        }
        // CTI said the number is vacant / unreachable (UNALLOCATED_NUMBER, NO_ROUTE_DESTINATION): redialing is pointless
        if (ChituCtiClient.isUnretryableHangupCause(reason)) return false;
        DialTask task = taskMapper.selectById(st.taskId);
        if (task == null || task.getRetryJson() == null || task.getRetryJson().isBlank()) return false;
        int maxRetry = 0;
        int intervalMin = 30;
        try {
            Map<?, ?> m = objectMapper.readValue(task.getRetryJson(), Map.class);
            maxRetry = Math.max(0, Math.min(5, toInt(m.get("maxRetry"), 0)));
            intervalMin = Math.max(1, Math.min(1440, toInt(m.get("intervalMin"), 30)));
        } catch (Exception ignored) {
            return false;
        }
        if (maxRetry <= 0) return false;
        DialLead lead = leadMapper.selectById(st.leadId);
        if (lead == null) return false;
        int currentRetry = lead.getRetryCount() == null ? 0 : lead.getRetryCount();
        if (currentRetry >= maxRetry) return false;
        LocalDateTime nextAt = endedNow.plusMinutes(intervalMin);
        int updated = jdbcTemplate.update(
                "UPDATE dial_lead SET status = 'pending', retry_count = ?, next_retry_at = ?, updated_at = ? "
                        + "WHERE id = ? AND status = 'calling'",
                currentRetry + 1, nextAt, endedNow, st.leadId
        );
        return updated > 0;
    }

    private void autoSyncCustomerToCrm(LiveCallState st, String finalGrade, LocalDateTime now) {
        boolean isHighA = finalGrade != null && finalGrade.startsWith("A");
        boolean isHighB = finalGrade != null && finalGrade.startsWith("B");
        boolean shouldConvert = isHighA || isHighB || st.markedValid;
        if (!shouldConvert || st.phone == null || st.phone.isBlank()) return;

        boolean assignToOwner = (isHighA || st.markedValid) && st.ownerUserId != null;
        CrmCustomer existing = crmCustomerMapper.selectOne(new LambdaQueryWrapper<CrmCustomer>()
                .eq(CrmCustomer::getTenantId, st.tenantId)
                .eq(CrmCustomer::getPhone, st.phone)
                .last("LIMIT 1"));
        if (existing != null) {
            updateExistingCrmCustomer(existing, st, finalGrade, assignToOwner, now);
            return;
        }

        CrmCustomer c = new CrmCustomer();
        c.setTenantId(st.tenantId);
        c.setOwnerUserId(assignToOwner ? st.ownerUserId : null);
        c.setName(truncate(st.username == null || st.username.isBlank() ? "意向客户" : st.username, 64));
        c.setPhone(truncate(st.phone, 32));
        c.setGrade(truncate(finalGrade == null ? "B类(一般)" : finalGrade, 32));
        c.setSource(truncate(st.scriptName == null ? "AI外呼转化" : st.scriptName, 64));
        c.setTagsJson(st.markedValid ? "[\"有效客户\",\"AI自动转化\"]" : "[\"AI自动转化\"]");
        c.setStatus(assignToOwner ? "following" : "sea");
        c.setSeaReason(assignToOwner ? "" : "AI高意向自动入池");
        c.setNextFollowAt(assignToOwner ? now.plusHours(2) : null);
        c.setLastCallAt(now);
        c.setCreatedAt(now);
        c.setUpdatedAt(now);
        try {
            crmCustomerMapper.insert(c);
        } catch (DataIntegrityViolationException race) {
            CrmCustomer retry = crmCustomerMapper.selectOne(new LambdaQueryWrapper<CrmCustomer>()
                    .eq(CrmCustomer::getTenantId, st.tenantId)
                    .eq(CrmCustomer::getPhone, st.phone)
                    .last("LIMIT 1"));
            if (retry != null) {
                updateExistingCrmCustomer(retry, st, finalGrade, assignToOwner, now);
            }
            return;
        }

        if (assignToOwner) {
            createAutoFollowReminder(st, c.getId(), c.getName(), c.getPhone(), now);
        }
    }

    private void updateExistingCrmCustomer(
            CrmCustomer existing, LiveCallState st, String finalGrade, boolean assignToOwner, LocalDateTime now
    ) {
        String mergedGrade = pickHigherGrade(existing.getGrade(), finalGrade);
        if ("sea".equals(existing.getStatus()) && assignToOwner) {
            int claimed = jdbcTemplate.update(
                    "UPDATE crm_customer SET owner_user_id = ?, status = 'following', sea_reason = '', grade = ?, "
                            + "next_follow_at = ?, last_call_at = ?, updated_at = ? "
                            + "WHERE id = ? AND status = 'sea' AND owner_user_id IS NULL",
                    st.ownerUserId, truncate(mergedGrade, 32), now.plusHours(2), now, now, existing.getId()
            );
            if (claimed > 0) {
                createAutoFollowReminder(st, existing.getId(), existing.getName(), existing.getPhone(), now);
                return;
            }
        }
        jdbcTemplate.update(
                "UPDATE crm_customer SET grade = ?, last_call_at = ?, updated_at = ? WHERE id = ?",
                truncate(mergedGrade, 32), now, now, existing.getId()
        );
    }

    private void createAutoFollowReminder(LiveCallState st, Long customerId, String name, String phone, LocalDateTime now) {
        CrmWorkReminder r = new CrmWorkReminder();
        r.setTenantId(st.tenantId);
        r.setOwnerUserId(st.ownerUserId);
        r.setCustomerId(customerId);
        r.setCallUuid(st.uuid);
        r.setTitle(truncate("高意向回访：" + name + "（" + phone + "）", 128));
        r.setRemindAt(now.plusHours(2));
        r.setStatus("pending");
        r.setCreatedAt(now);
        crmReminderMapper.insert(r);
    }

    private String pickHigherGrade(String oldGrade, String newGrade) {
        int oldRank = gradePriority(oldGrade);
        int newRank = gradePriority(newGrade);
        if (newRank > oldRank && newGrade != null && !newGrade.isBlank()) return newGrade;
        return oldGrade != null && !oldGrade.isBlank() ? oldGrade : (newGrade == null ? "B类(一般)" : newGrade);
    }

    private int gradePriority(String g) {
        if (g == null || g.isBlank()) return 0;
        char c = Character.toUpperCase(g.trim().charAt(0));
        return switch (c) {
            case 'A' -> 5;
            case 'B' -> 4;
            case 'C' -> 3;
            case 'D' -> 2;
            case 'E' -> 1;
            default -> 0;
        };
    }

    @Scheduled(fixedDelay = 30000)
    public void reapStaleCalls() {
        LocalDateTime now = LocalDateTime.now();
        for (LiveCallState st : liveCalls.values()) {
            if (st.intention == 9) continue;
            LocalDateTime lastAct = st.lastActivityAt != null ? st.lastActivityAt : st.startedAt;
            long idleSec = Duration.between(lastAct, now).getSeconds();
            if ((st.intention == 0 && idleSec > STALE_RINGING_SECONDS)
                    || (st.intention == 2 && idleSec > STALE_TALKING_SECONDS)) {
                log.warn("Reaping stale call {} (intention={}, idle={}s)", st.uuid, st.intention, idleSec);
                String audioPath = "";
                try {
                    Map<String, Object> res = runtimeClient.controlLiveCall(st.uuid, Map.of("action", "hangup"));
                    if (res != null && res.get("audioPath") != null) {
                        audioPath = String.valueOf(res.get("audioPath"));
                    }
                } catch (Exception ignored) {
                }
                finalizeCall(st, "超时自动回收挂断", st.grade, audioPath);
                tryChituCtiHangupAsync(st, 0);
            }
        }
        evictOldEndedCalls();
        // Recording addresses learned from CTI events are kept a little longer than the recording sync looks back
        long recordingCutoffMs = System.currentTimeMillis() - CTI_RECORDING_MEMORY_TTL_MS;
        ctiRecordingUrls.entrySet().removeIf(entry -> entry.getValue().notedAtMs() < recordingCutoffMs);
        // Clean ALL ended externalCallId aliases (primary + FS secondary) older than 120s
        LocalDateTime aliasCutoff = now.minusSeconds(120);
        for (LiveCallState st : liveCalls.values()) {
            if (st.intention == 9 && st.endedAt != null && st.endedAt.isBefore(aliasCutoff)) {
                if (st.externalCallId != null && !st.externalCallId.isEmpty()) {
                    externalToInternalUuid.remove(st.externalCallId, st.uuid);
                }
                for (String alias : st.externalAliases) {
                    externalToInternalUuid.remove(alias, st.uuid);
                }
                st.externalAliases.clear();
            }
        }
    }

    public Map<String, Object> toCallView(LiveCallState st) {
        synchronized (st) {
            return toCallViewLocked(st);
        }
    }

    private Map<String, Object> toCallViewLocked(LiveCallState st) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uuid", st.uuid);
        m.put("externalCallId", st.externalCallId);
        m.put("dialMode", st.dialMode);
        m.put("direction", st.direction);
        m.put("phone", st.phone);
        m.put("username", st.username);
        m.put("companyName", st.companyName);
        m.put("taskId", st.taskId);
        m.put("taskName", st.taskName);
        m.put("scriptId", st.scriptId);
        m.put("scriptName", st.scriptName);
        m.put("intention", st.intention);
        m.put("talkCount", st.talkCount.get());
        m.put("turnEpoch", st.turnEpoch);
        m.put("grade", st.grade);
        m.put("durationSec", calcDurationSec(st));
        m.put("monitoring", st.monitoring);
        m.put("handover", st.handover);
        m.put("markedValid", st.markedValid);
        m.put("remark", st.remark);
        m.put("endReason", st.endReason);
        m.put("chatList", new ArrayList<>(st.chatList));
        return m;
    }

    private void appendChatLocked(LiveCallState st, Map<String, Object> item) {
        st.chatList.add(item);
        if (st.chatList.size() > MAX_CHAT_ITEMS) {
            st.chatList.remove(0);
        }
    }

    private boolean isDuplicateEventLocked(LiveCallState st, String eventId) {
        if (eventId == null || eventId.isBlank()) return false;
        if (st.seenEventIds.contains(eventId)) return true;
        st.seenEventIds.add(eventId);
        if (st.seenEventIds.size() > MAX_SEEN_EVENT_IDS) {
            Iterator<String> it = st.seenEventIds.iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        return false;
    }

    private String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private LiveCallState requireCallAccess(AuthUser user, String callUuid) {
        LiveCallState st = liveCalls.get(callUuid);
        if (st == null || !Objects.equals(st.tenantId, user.tenantId())) {
            throw new BizException(404, "实时通话会话不存在或已过期");
        }
        if (!user.isAdmin() && !Objects.equals(st.ownerUserId, user.id())) {
            throw new BizException(403, "无权操作他人通话会话");
        }
        return st;
    }

    private CallRecord findRecord(String uuid) {
        return recordMapper.selectOne(new LambdaQueryWrapper<CallRecord>().eq(CallRecord::getCallUuid, uuid));
    }

    private void persistTurn(
            String callUuid, int seq, int epoch, String role, String text,
            Long nodeId, String nodeName, Object decisionTrace
    ) {
        persistTurn(callUuid, seq, epoch, role, text, nodeId, nodeName, decisionTrace, null, null);
    }

    private void persistTurn(
            String callUuid, int seq, int epoch, String role, String text,
            Long nodeId, String nodeName, Object decisionTrace,
            Integer audioStartMs, Integer audioEndMs
    ) {
        try {
            CallTurn t = new CallTurn();
            t.setCallUuid(callUuid);
            t.setTurnSeq(seq);
            t.setEpochNo(epoch);
            t.setRole(role);
            t.setTextContent(text);
            t.setNodeId(nodeId);
            t.setNodeName(nodeName == null ? "" : (nodeName.length() > 128 ? nodeName.substring(0, 128) : nodeName));
            t.setDecisionTraceJson(decisionTrace == null ? null : objectMapper.writeValueAsString(decisionTrace));
            t.setAudioStartMs(audioStartMs);
            t.setAudioEndMs(audioEndMs);
            t.setCreatedAt(LocalDateTime.now());
            turnMapper.insert(t);
        } catch (Exception e) {
            log.debug("Failed to persist call_turn for {}: {}", callUuid, e.getMessage());
        }
    }

    private int calcDurationSec(LiveCallState st) {
        if (st.answeredAt == null) {
            return 0;
        }
        LocalDateTime end = st.endedAt != null ? st.endedAt : LocalDateTime.now();
        return (int) Math.max(0, Duration.between(st.answeredAt, end).getSeconds());
    }

    private void evictOldEndedCalls() {
        int excess = liveCalls.size() - MAX_TRACKED_LIVE_CALLS;
        if (excess <= 0) return;
        liveCalls.values().stream()
                .filter(c -> c.intention == 9)
                .sorted(Comparator.comparing(c -> c.endedAt != null ? c.endedAt : c.startedAt))
                .limit(Math.max(20, excess))
                .forEach(c -> {
                    liveCalls.remove(c.uuid);
                    externalToInternalUuid.values().removeIf(v -> v.equals(c.uuid));
                });
    }

    private String extractCompany(String varsJson) {
        if (varsJson == null || varsJson.isBlank()) return "普通外呼客户";
        try {
            Map<?, ?> m = objectMapper.readValue(varsJson, Map.class);
            Object c = m.get("company");
            if (c != null && !String.valueOf(c).isBlank()) return String.valueOf(c);
        } catch (Exception ignored) {
        }
        return "普通外呼客户";
    }

    private String nowHms() {
        return LocalDateTime.now().format(HMS);
    }

    private int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (Exception e) {
            return def;
        }
    }

    /** A non-negative integer, or null when {@code v} is missing or is not one. */
    private Integer nonNegativeInt(Object v) {
        if (v == null) return null;
        try {
            if (v instanceof Number n) {
                long l = n.longValue();
                if (l < 0 || l > Integer.MAX_VALUE || l != n.doubleValue()) return null;
                return (int) l;
            }
            long l = Long.parseLong(String.valueOf(v).trim());
            return (l < 0 || l > Integer.MAX_VALUE) ? null : (int) l;
        } catch (Exception e) {
            return null;
        }
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return null;
        }
    }
}
