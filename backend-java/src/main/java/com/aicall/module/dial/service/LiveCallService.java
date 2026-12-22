package com.aicall.module.dial.service;

import com.aicall.bridge.ChituCtiClient;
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

    private final Map<String, LiveCallState> liveCalls = new ConcurrentHashMap<>();
    private final Map<String, String> externalToInternalUuid = new ConcurrentHashMap<>();
    private final Map<Long, LocalDateTime> lastCallEndByOwner = new ConcurrentHashMap<>();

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
    private final InfraSyncService infraSyncService;
    private final CallWebSocketHandler wsHandler;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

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
        this.infraSyncService = infraSyncService;
        this.wsHandler = wsHandler;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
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

    public void bindExternalCallId(LiveCallState st, String dialMode, String externalCallId) {
        if (st == null) return;
        String safeMode = normalizeDialMode(dialMode);
        String safeExt = truncate(externalCallId == null ? "" : externalCallId.trim(), 64);
        synchronized (st) {
            st.dialMode = safeMode;
            st.externalCallId = safeExt;
        }
        if (!safeExt.isEmpty()) {
            st.externalAliases.add(safeExt);
            externalToInternalUuid.put(safeExt, st.uuid);
            jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", safeExt, st.uuid);
        }
    }

    /**
     * Bind an additional external alias (e.g. FreeSWITCH call_uuid from audiows meta.call_id)
     * without clobbering an existing CRM callId already stored on st.externalCallId, and mark
     * mediaAttached=true so subsequent concurrent calls cannot hijack this session.
     */
    public void addExternalAlias(LiveCallState st, String dialMode, String aliasCallId) {
        if (st == null) return;
        String safeMode = normalizeDialMode(dialMode);
        String safeAlias = truncate(aliasCallId == null ? "" : aliasCallId.trim(), 64);
        boolean shouldPersistPrimary = false;
        synchronized (st) {
            st.dialMode = safeMode;
            st.mediaAttached = true;
            if (!safeAlias.isEmpty() && (st.externalCallId == null || st.externalCallId.isBlank())) {
                st.externalCallId = safeAlias;
                shouldPersistPrimary = true;
            }
        }
        if (!safeAlias.isEmpty()) {
            st.externalAliases.add(safeAlias);
            externalToInternalUuid.put(safeAlias, st.uuid);
            if (shouldPersistPrimary) {
                jdbcTemplate.update("UPDATE call_record SET external_call_id = ? WHERE call_uuid = ?", safeAlias, st.uuid);
            }
        }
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
                synchronized (st) {
                    if (isDuplicateEventLocked(st, eventId)) return;
                    if (st.intention != 0) return;
                    st.intention = 2;
                    answeredNow = LocalDateTime.now();
                    st.answeredAt = answeredNow;
                    st.lastActivityAt = answeredNow;
                    String entryName = String.valueOf(event.getOrDefault("nodeName", "开场白"));
                    appendChatLocked(st, Map.of("type", "divider", "text", nowHms() + " · 客户已接通，进入「" + entryName + "」"));
                    viewSnapshot = toCallViewLocked(st);
                }

                jdbcTemplate.update(
                        "UPDATE call_record SET status = 'talking', answered_at = ? WHERE call_uuid = ? AND status = 'ringing'",
                        answeredNow, internalUuid
                );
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
                        toLong(event.get("nodeId")), nodeName, event.get("decisionTrace"));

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
        runtimeClient.controlLiveCall(callUuid, Map.of("action", "agent_say", "text", clean));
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
        persistTurn(callUuid, seq, epoch, "agent", clean, null, "人工接管", null);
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
        String safeAudioPath = truncate(audioPath == null ? "" : audioPath.trim(), 255);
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

        jdbcTemplate.update(
                "UPDATE call_record SET status = 'ended', outcome = ?, duration_sec = ?, rounds = ?, grade = ?, "
                        + "audio_path = CASE WHEN ? <> '' THEN ? ELSE audio_path END, ended_at = ? WHERE call_uuid = ?",
                safeReason, durSec, rounds, finalGrade, safeAudioPath, safeAudioPath, endedNow, st.uuid
        );

        boolean shouldIncrementTaskDone = false;
        if (st.leadId != null) {
            int updatedLead = jdbcTemplate.update(
                    "UPDATE dial_lead SET status = 'done', updated_at = ? WHERE id = ? AND status = 'calling'",
                    endedNow, st.leadId
            );
            shouldIncrementTaskDone = updatedLead > 0;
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
                st.tenantId, st.ownerUserId, hookPayload, st.answeredAt != null || durSec > 0, finalGrade
        );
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
            t.setCreatedAt(LocalDateTime.now());
            turnMapper.insert(t);
        } catch (Exception e) {
            log.debug("Failed to persist call_turn for {}: {}", callUuid, e.getMessage());
        }
    }

    private int calcDurationSec(LiveCallState st) {
        LocalDateTime start = st.answeredAt != null ? st.answeredAt : st.startedAt;
        LocalDateTime end = st.endedAt != null ? st.endedAt : LocalDateTime.now();
        return (int) Math.max(0, Duration.between(start, end).getSeconds());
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
