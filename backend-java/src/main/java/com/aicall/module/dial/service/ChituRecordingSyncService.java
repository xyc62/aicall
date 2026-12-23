package com.aicall.module.dial.service;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.module.dial.entity.CallRecord;
import com.aicall.module.dial.mapper.CallRecordMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Replaces the local WAV of finished Chitu calls with the recording Chitu keeps.
 *
 * The voice runtime only keeps its own WAV for about an hour, so a while after hang-up the call is looked up through
 * the Chitu 6.0.x query API and {@code call_record.audio_path} is pointed at the remote file, which the playback
 * endpoint then proxies. A call whose recording is not there yet is retried a few times with backoff; one that
 * never shows up is given up rather than being asked for on every pass.
 *
 * A call is looked up in this order:
 * <ol>
 *   <li>6.20 {@code queryCallRecordDetail}, by the callId stored for the call;</li>
 *   <li>the recording address the CTI announced while the call was live (589 / 519 / 515 events);</li>
 *   <li>6.18 {@code queryCallRecords}, by the line's extension, the callee number and the time the call started.
 *       This is what finds calls whose stored id is not Chitu's own (a SIP line's client Call-ID, or no id at all);
 *       it also corrects {@code call_record.external_call_id} to Chitu's real callId and completes a hang-up
 *       outcome that says nothing more than "timed out".</li>
 * </ol>
 */
@Service
public class ChituRecordingSyncService {
    private static final Logger log = LoggerFactory.getLogger(ChituRecordingSyncService.class);

    /** Calls are first looked up this long after hang-up, which gives Chitu time to finalize the recording. */
    static final Duration SYNC_DELAY = Duration.ofMinutes(10);
    /** Calls that ended earlier than this are never looked up again. */
    static final Duration LOOKBACK_WINDOW = Duration.ofHours(24);
    /** Calls looked up per pass. */
    static final int BATCH_SIZE = 20;
    /** Retries after the first failed lookup; once they are used up the call is left alone. */
    static final int MAX_RETRIES = 6;
    /** A failed call is not looked up again before this has passed. */
    static final Duration RETRY_BACKOFF = Duration.ofMinutes(5);
    /** Retry bookkeeping older than this is dropped: by then the call has left the lookback window. */
    static final Duration RETRY_STATE_TTL = Duration.ofHours(24);
    /**
     * How long one pass may spend on lookups before it stops and leaves the rest to the next pass. An unreachable
     * Chitu query service must not hold the scheduler thread for the batch's combined timeouts.
     */
    static final Duration MAX_PASS_DURATION = Duration.ofSeconds(5);
    /** call_record.audio_path is VARCHAR(255). */
    private static final int MAX_AUDIO_PATH_LEN = 255;
    /** call_record.outcome holds at most this many characters. */
    private static final int MAX_OUTCOME_LEN = 128;
    /** Outcome finalizeCall writes when a call ends without a more specific reason. */
    private static final String PLACEHOLDER_OUTCOME = "通话结束";

    private final CallRecordMapper recordMapper;
    private final SipLineMapper lineMapper;
    private final JdbcTemplate jdbcTemplate;
    private final ChituCtiClient chituCtiClient;
    private final SystemConfigService configService;
    /**
     * Resolved lazily on purpose: it is only asked for recording addresses the CTI announced, and the live call
     * service must never have to be built before this one (or the other way round) for that.
     */
    private final ObjectProvider<LiveCallService> liveCallServiceProvider;
    private final Clock clock;
    /** callUuid -> how many lookups failed and when the next one is allowed; only ever touched by one pass at a time. */
    private final ConcurrentHashMap<String, RetryState> retryStates = new ConcurrentHashMap<>();
    /** Last configuration problem that was reported, so that it is logged once rather than on every pass. */
    private volatile String lastConfigIssue = "";

    private record RetryState(int failures, long nextAttemptAtMs, long firstSeenAtMs) {}

    public ChituRecordingSyncService(
            CallRecordMapper recordMapper,
            SipLineMapper lineMapper,
            JdbcTemplate jdbcTemplate,
            ChituCtiClient chituCtiClient,
            SystemConfigService configService,
            ObjectProvider<LiveCallService> liveCallServiceProvider,
            ObjectProvider<Clock> clockProvider
    ) {
        this.recordMapper = recordMapper;
        this.lineMapper = lineMapper;
        this.jdbcTemplate = jdbcTemplate;
        this.chituCtiClient = chituCtiClient;
        this.configService = configService;
        this.liveCallServiceProvider = liveCallServiceProvider;
        this.clock = clockProvider.getIfAvailable(Clock::systemDefaultZone);
    }

    /**
     * Looks up the Chitu recording of recently ended calls and repoints their {@code audio_path} at it.
     * Does nothing unless a usable record query URL is configured or can be derived, and never throws: a failed
     * pass is logged and simply runs again a minute later. Serialized so that overlapping triggers (the scheduler
     * and a manual run) never ask for the same call twice.
     */
    @Scheduled(fixedDelay = 60_000L, initialDelay = 30_000L)
    public synchronized void syncPendingRecordings() {
        try {
            runPass();
        } catch (Exception ex) {
            log.warn("Chitu recording sync pass aborted: {}", ex.getClass().getSimpleName());
        }
    }

    private void runPass() {
        Map<String, Object> cfg = configService.getDecryptedSection("cti");
        String queryBaseUrl = chituCtiClient.resolveRecordQueryBaseUrl(cfg);
        String audioBaseUrl = chituCtiClient.resolveRecordAudioBaseUrl(cfg);
        if (queryBaseUrl.isEmpty() || audioBaseUrl.isEmpty()) {
            reportUnresolvedQueryBaseUrl(cfg);
            return;
        }
        lastConfigIssue = "";

        long nowMs = clock.millis();
        evictExpiredRetryStates(nowMs);
        // Cursor-paginated scan so >500 backed-off / unanswered calls can never starve newer calls
        Set<String> notDue = callUuidsNotDue(nowMs);
        List<CallRecord> candidates = selectDueCandidates(LocalDateTime.now(clock), notDue);

        long passStartNanos = System.nanoTime();
        int lookups = 0;
        for (CallRecord record : candidates) {
            if (lookups > 0 && System.nanoTime() - passStartNanos > MAX_PASS_DURATION.toNanos()) {
                log.info("Chitu recording sync stopped early after {} lookups; {} calls wait for the next pass",
                        lookups, candidates.size() - lookups);
                break;
            }
            String callUuid = record.getCallUuid();
            if (callUuid == null || callUuid.isBlank() || notDue.contains(callUuid)) continue;
            lookups++;
            try {
                syncCall(record, cfg, nowMs);
            } catch (Exception ex) {
                log.warn("Chitu recording sync of call {} failed: {}", callUuid, ex.getClass().getSimpleName());
            }
        }
    }

    /**
     * Calls ended between ten minutes and a day ago whose recording is still the local one, or is missing, and for
     * which something can still be looked up:
     * <ul>
     *   <li>the stored callId can be asked for (6.20), or the call went out on a real line (chitu_ws / sip_rtp), so
     *       it can be found by extension and number (6.18) — a simulated line has no Chitu call behind it;</li>
     *   <li>and either the call was answered (so Chitu has a recording of it), or its callId / hang-up outcome still
     *       need completing. A call that was never answered has no recording to wait for: once 6.18 has completed
     *       what it could, asking again would only ever come back empty.</li>
     * </ul>
     */
    private List<CallRecord> selectDueCandidates(LocalDateTime now, Set<String> notDue) {
        LocalDateTime from = now.minus(LOOKBACK_WINDOW);
        LocalDateTime to = now.minus(SYNC_DELAY);
        List<CallRecord> due = new java.util.ArrayList<>(BATCH_SIZE);
        Long cursorId = 0L;
        int pages = 0;
        while (due.size() < BATCH_SIZE && pages < 50) {
            pages++;
            LambdaQueryWrapper<CallRecord> qw = new LambdaQueryWrapper<CallRecord>()
                    .select(CallRecord::getId, CallRecord::getCallUuid, CallRecord::getExternalCallId, CallRecord::getLineId,
                            CallRecord::getPhone, CallRecord::getStartedAt, CallRecord::getAnsweredAt,
                            CallRecord::getRounds, CallRecord::getOutcome)
                    .eq(CallRecord::getStatus, "ended")
                    .gt(CallRecord::getId, cursorId)
                    .between(CallRecord::getEndedAt, from, to)
                    .and(w -> w.isNull(CallRecord::getAudioPath)
                            .or().eq(CallRecord::getAudioPath, "")
                            .or(x -> x.notLikeRight(CallRecord::getAudioPath, "http://")
                                    .notLikeRight(CallRecord::getAudioPath, "https://")))
                    .and(w -> w.ne(CallRecord::getExternalCallId, "")
                            .or(x -> x.isNotNull(CallRecord::getLineId)
                                    .exists("SELECT 1 FROM sip_line sl WHERE sl.id = call_record.line_id "
                                            + "AND LOWER(COALESCE(sl.dial_mode, '')) IN ('chitu_ws', 'sip_rtp')")))
                    .and(w -> w.isNotNull(CallRecord::getAnsweredAt)
                            .or().gt(CallRecord::getRounds, 0)
                            .or().eq(CallRecord::getExternalCallId, "")
                            .or(x -> x.isNull(CallRecord::getOutcome)
                                    .or().eq(CallRecord::getOutcome, "")
                                    .or().eq(CallRecord::getOutcome, PLACEHOLDER_OUTCOME)
                                    .or().like(CallRecord::getOutcome, "自动回收")
                                    .or().like(CallRecord::getOutcome, "未接听")))
                    .orderByAsc(CallRecord::getId)
                    .last("LIMIT " + (BATCH_SIZE * 2));
            List<CallRecord> page = recordMapper.selectList(qw);
            if (page.isEmpty()) break;
            for (CallRecord rec : page) {
                if (rec.getId() != null && rec.getId() > cursorId) cursorId = rec.getId();
                String uuid = rec.getCallUuid();
                if (uuid == null || uuid.isBlank() || notDue.contains(uuid)) continue;
                due.add(rec);
                if (due.size() >= BATCH_SIZE) break;
            }
            if (page.size() < BATCH_SIZE * 2) break;
        }
        return due;
    }

    /**
     * One lookup of a call; never throws. See the class comment for the order the sources are tried in.
     */
    private void syncCall(CallRecord rec, Map<String, Object> cfg, long nowMs) {
        String callUuid = rec.getCallUuid();
        String storedCallId = rec.getExternalCallId() == null ? "" : rec.getExternalCallId().trim();
        String storedOutcome = rec.getOutcome() == null ? "" : rec.getOutcome().trim();
        boolean answered = isAnswered(rec);

        // Step A: 6.20 with the callId stored for the call
        ChituCtiClient.RecordDetailResult detail = null;
        if (!storedCallId.isEmpty()) {
            detail = chituCtiClient.queryCallRecordDetail(storedCallId);
            String audioUrl = detail.audioUrl() == null ? "" : detail.audioUrl().trim();
            if (detail.ok() && !audioUrl.isEmpty() && audioUrl.length() <= MAX_AUDIO_PATH_LEN) {
                replaceAudioPath(callUuid, audioUrl);
                retryStates.remove(callUuid);
                log.info("Chitu recording replaced the local one for call {}: {}", callUuid, audioUrl);
                return;
            }
        }

        // Step B: 6.18 by extension + callee number + start time. Skipped when the query service itself did not
        // answer: the list is served by the same service, so it could not answer either.
        ChituCtiClient.CallRecordMatchResult match = null;
        if (detail == null || detail.code() != 0) {
            match = lookupByLineAndPhone(rec, cfg, answered);
        }
        boolean found = match != null && match.ok();
        if (found) {
            applyCallRecordMatch(callUuid, storedCallId, storedOutcome, match);
        }

        String audioUrl = found && match.audioUrl() != null ? match.audioUrl().trim() : "";
        boolean recordingStored = !audioUrl.isEmpty() && chituCtiClient.isAllowedRemoteRecordingUrl(audioUrl);
        if (!recordingStored) {
            // The recording the CTI announced while the call was live (589 / 519 / 515) needs no lookup at all
            String announced = announcedRecordingUrl(callUuid);
            if (!announced.isEmpty()) {
                replaceAudioPath(callUuid, announced);
                recordingStored = true;
                audioUrl = announced;
            }
        }
        if (recordingStored) {
            retryStates.remove(callUuid);
            log.info("Chitu recording replaced the local one for call {}: {}", callUuid, audioUrl);
            return;
        }
        if (found && !answered) {
            // The call was never answered, so Chitu has no recording of it: there is nothing to wait for
            retryStates.put(callUuid, new RetryState(1, Long.MAX_VALUE, nowMs));
            log.info("Chitu has no recording of the unanswered call {}; its callId and outcome are complete", callUuid);
            return;
        }
        recordFailedLookup(callUuid, detail, match);
    }

    /**
     * 6.18: the Chitu call record of a call, found by the extension of its line, the callee number and the time the
     * call started. Null when there is nothing to look it up by: no line, no number, no start time, a line that is
     * gone or simulated, or no Chitu tenant known for the extension.
     */
    private ChituCtiClient.CallRecordMatchResult lookupByLineAndPhone(
            CallRecord rec, Map<String, Object> cfg, boolean answered
    ) {
        if (rec.getLineId() == null || rec.getStartedAt() == null) return null;
        if (rec.getPhone() == null || rec.getPhone().isBlank()) return null;
        SipLine line;
        try {
            line = lineMapper.selectById(rec.getLineId());
        } catch (Exception ex) {
            log.debug("Line {} of a call could not be loaded for the Chitu lookup: {}", rec.getLineId(), ex.toString());
            return null;
        }
        if (line == null || "sim".equals(LiveCallService.normalizeDialMode(line.getDialMode()))) return null;
        String ext = line.getWsExt() != null && !line.getWsExt().isBlank()
                ? line.getWsExt().trim()
                : (line.getUsername() == null ? "" : line.getUsername().trim());
        if (ext.isEmpty()) return null;
        String tenantId = ChituCtiClient.extractTenantIdFromExtension(ext, cfg);
        if (tenantId.isEmpty()) {
            log.debug("Call {} cannot be looked up by extension: no Chitu tenant is known for extension {}",
                    rec.getCallUuid(), ext);
            return null;
        }
        return chituCtiClient.queryCallRecordsByExtAndPhone(tenantId, ext, rec.getPhone(), rec.getStartedAt(), answered);
    }

    /**
     * Applies what 6.18 found. Chitu's real callId replaces the stored one; the recording address is stored when the
     * record has one; and a hang-up outcome that says nothing (blank, or a generic timeout) is completed with the
     * cause Chitu reported — an outcome that already describes how the call ended is left alone.
     */
    private void applyCallRecordMatch(
            String callUuid, String storedCallId, String storedOutcome, ChituCtiClient.CallRecordMatchResult match
    ) {
        String ctiCallId = match.ctiCallId() == null ? "" : match.ctiCallId().trim();
        String audioUrl = match.audioUrl() == null ? "" : match.audioUrl().trim();
        if (!audioUrl.isEmpty() && !chituCtiClient.isAllowedRemoteRecordingUrl(audioUrl)) {
            log.warn("Recording address Chitu reported for call {} is not on the configured recording base, ignored", callUuid);
            audioUrl = "";
        }
        if (!ctiCallId.isEmpty() || !audioUrl.isEmpty()) {
            jdbcTemplate.update(
                    "UPDATE call_record SET "
                            + "external_call_id = CASE WHEN ? <> '' THEN ? ELSE external_call_id END, "
                            + "audio_path = CASE WHEN ? <> '' THEN ? ELSE audio_path END "
                            + "WHERE call_uuid = ?",
                    ctiCallId, ctiCallId, audioUrl, audioUrl, callUuid
            );
        }
        String zhCause = ChituCtiClient.mapHangupCauseToZh(match.hangupCause());
        boolean completeOutcome = !zhCause.isEmpty() && isGenericOutcome(storedOutcome);
        if (completeOutcome) {
            // Guarded on the outcome that was read: whatever is stored meanwhile (a complete result) is kept
            jdbcTemplate.update(
                    "UPDATE call_record SET outcome = ? WHERE call_uuid = ? "
                            + "AND (outcome IS NULL OR outcome = '' OR outcome = ?)",
                    zhCause.length() > MAX_OUTCOME_LEN ? zhCause.substring(0, MAX_OUTCOME_LEN) : zhCause,
                    callUuid, storedOutcome
            );
        }
        log.info("Chitu call record found for call {}: callId '{}' -> '{}', outcome '{}' -> '{}', recording '{}'",
                callUuid, storedCallId, ctiCallId, storedOutcome, completeOutcome ? zhCause : "(kept)", audioUrl);
    }

    /** Recording address the CTI announced for a call and that is still allowed, or "". */
    private String announcedRecordingUrl(String callUuid) {
        LiveCallService liveCalls = liveCallServiceProvider.getIfAvailable();
        String url = liveCalls == null ? "" : liveCalls.getCtiRecordingUrl(callUuid);
        if (url == null || url.isBlank() || url.length() > MAX_AUDIO_PATH_LEN) return "";
        // It was validated when it was learned; the recording base may have been reconfigured since
        return chituCtiClient.isAllowedRemoteRecordingUrl(url) ? url : "";
    }

    /** Points call_record.audio_path at the Chitu recording, unless a remote address is stored there already. */
    private void replaceAudioPath(String callUuid, String audioUrl) {
        jdbcTemplate.update(
                "UPDATE call_record SET audio_path = ? WHERE call_uuid = ? "
                        + "AND (audio_path IS NULL OR audio_path = '' "
                        + "OR (audio_path NOT LIKE 'http://%' AND audio_path NOT LIKE 'https://%'))",
                audioUrl, callUuid
        );
    }

    /** Same as the answered test of the call list: answered, or at least one customer turn was recorded. */
    private static boolean isAnswered(CallRecord rec) {
        return rec.getAnsweredAt() != null || (rec.getRounds() != null && rec.getRounds() > 0);
    }

    /**
     * Whether {@code outcome} says nothing about why the call ended — blank, the placeholder「通话结束」, or a generic
     * timeout such as「超时自动回收挂断」/「SIP 外呼无应答（30 秒内对端未接听）」— so that the cause Chitu reported
     * may take its place. Mirrors the outcome conditions of {@link #selectCandidates}.
     */
    static boolean isGenericOutcome(String outcome) {
        String s = outcome == null ? "" : outcome.trim();
        return s.isEmpty() || PLACEHOLDER_OUTCOME.equals(s) || s.contains("自动回收") || s.contains("未接听");
    }

    private void recordFailedLookup(
            String callUuid, ChituCtiClient.RecordDetailResult detail, ChituCtiClient.CallRecordMatchResult match
    ) {
        long nowMs = clock.millis();
        RetryState previous = retryStates.get(callUuid);
        int failures = (previous == null ? 0 : previous.failures()) + 1;
        long firstSeenAtMs = previous == null ? nowMs : previous.firstSeenAtMs();
        boolean requestFailed = detail != null && detail.code() == 0;
        String reason = logSafe(detail != null ? detail.message() : (match == null ? "" : match.message()));

        if (failures > MAX_RETRIES) {
            retryStates.put(callUuid, new RetryState(failures, Long.MAX_VALUE, firstSeenAtMs));
            log.info("Chitu has no recording for call {} after {} lookups, giving up: {}", callUuid, failures, reason);
            return;
        }
        retryStates.put(callUuid, new RetryState(failures, nowMs + RETRY_BACKOFF.toMillis(), firstSeenAtMs));
        if (requestFailed) {
            log.warn("Chitu recording lookup failed for call {} (attempt {} of {}), retrying in {} minutes: {}",
                    callUuid, failures, MAX_RETRIES + 1, RETRY_BACKOFF.toMinutes(), reason);
        } else {
            log.info("Chitu recording not available yet for call {} (attempt {} of {}), retrying in {} minutes: {}",
                    callUuid, failures, MAX_RETRIES + 1, RETRY_BACKOFF.toMinutes(), reason);
        }
    }

    /** Calls that must not be looked up again yet: still backing off, or given up until they leave the lookback window. */
    private Set<String> callUuidsNotDue(long nowMs) {
        Set<String> notDue = new HashSet<>();
        retryStates.forEach((callUuid, state) -> {
            if (nowMs < state.nextAttemptAtMs()) notDue.add(callUuid);
        });
        return notDue;
    }

    private void evictExpiredRetryStates(long nowMs) {
        long ttlMs = RETRY_STATE_TTL.toMillis();
        retryStates.entrySet().removeIf(entry -> nowMs - entry.getValue().firstSeenAtMs() > ttlMs);
    }

    private void reportUnresolvedQueryBaseUrl(Map<String, Object> cfg) {
        Object explicit = cfg == null ? null : cfg.get("recordQueryBaseUrl");
        if (explicit == null || String.valueOf(explicit).isBlank()) {
            // Nothing to resolve from: Chitu recording sync is simply not in use on this deployment
            log.debug("Chitu recording sync skipped: no record query URL configured and no CTI host to derive it from");
            return;
        }
        String issue = "赤兔录音查询地址 (recordQueryBaseUrl) 不是合法的 http(s) 地址，录音同步已暂停，请修正全局配置";
        if (!issue.equals(lastConfigIssue)) {
            lastConfigIssue = issue;
            log.warn(issue);
        }
    }

    /** Message from the CTI side made safe for a single log line. */
    private static String logSafe(String message) {
        String s = message == null ? "" : message.replaceAll("[\\r\\n\\t]", " ").trim();
        return s.length() <= 120 ? s : s.substring(0, 120) + "…";
    }
}
