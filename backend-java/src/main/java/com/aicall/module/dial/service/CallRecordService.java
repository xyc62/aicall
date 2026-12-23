package com.aicall.module.dial.service;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.crm.entity.CrmWorkReminder;
import com.aicall.module.crm.mapper.CrmWorkReminderMapper;
import com.aicall.module.dial.entity.CallRecord;
import com.aicall.module.dial.entity.CallTurn;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.CallRecordMapper;
import com.aicall.module.dial.mapper.CallTurnMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class CallRecordService {
    private static final Logger log = LoggerFactory.getLogger(CallRecordService.class);
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter MD_FMT = DateTimeFormatter.ofPattern("MM-dd");
    private static final int REMOTE_RECORDING_TIMEOUT_SEC = 8;
    private static final long MAX_REMOTE_RECORDING_BYTES = 50L * 1024 * 1024;
    /**
     * Fetches remote Chitu recordings for playback. Redirects are never followed: only the address that was
     * allow-listed by host may be contacted, not wherever it points.
     */
    private static final HttpClient REMOTE_RECORDING_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    /** Recording bytes with the MIME type to serve them as and the file extension that MIME type implies. */
    public record AudioPayload(byte[] bytes, String contentType, String extension) {}

    private final CallRecordMapper recordMapper;
    private final CallTurnMapper turnMapper;
    private final BotScriptMapper scriptMapper;
    private final DialTaskMapper taskMapper;
    private final SipLineMapper lineMapper;
    private final CrmWorkReminderMapper reminderMapper;
    private final LiveCallService liveCallService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituCtiClient chituCtiClient;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    public CallRecordService(
            CallRecordMapper recordMapper,
            CallTurnMapper turnMapper,
            BotScriptMapper scriptMapper,
            DialTaskMapper taskMapper,
            SipLineMapper lineMapper,
            CrmWorkReminderMapper reminderMapper,
            LiveCallService liveCallService,
            VoiceRuntimeClient runtimeClient,
            ChituCtiClient chituCtiClient,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper
    ) {
        this.recordMapper = recordMapper;
        this.turnMapper = turnMapper;
        this.scriptMapper = scriptMapper;
        this.taskMapper = taskMapper;
        this.lineMapper = lineMapper;
        this.reminderMapper = reminderMapper;
        this.liveCallService = liveCallService;
        this.runtimeClient = runtimeClient;
        this.chituCtiClient = chituCtiClient;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> listRecords(
            AuthUser user,
            String q,
            String grade,
            String direction,
            Boolean markedValid,
            int limit
    ) {
        return listRecords(user, q, grade, direction, markedValid, 1, limit);
    }

    public Map<String, Object> listRecords(
            AuthUser user,
            String q,
            String grade,
            String direction,
            Boolean markedValid,
            int page,
            int pageSize
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(pageSize, 200));
        long offset = (long) (safePage - 1) * safeSize;
        LambdaQueryWrapper<CallRecord> qw = buildFilterQuery(user, q, grade, direction, markedValid);
        qw.orderByDesc(CallRecord::getId).last("LIMIT " + safeSize + " OFFSET " + offset);
        List<CallRecord> rows = recordMapper.selectList(qw);

        Map<Long, String> scriptNames = loadScriptNames(user.tenantId());
        Map<Long, String> taskNames = loadTaskNames(user.tenantId());

        List<Map<String, Object>> items = rows.stream()
                .map(r -> toRecordSummary(r, scriptNames, taskNames))
                .toList();

        // SQL aggregate summary over ALL matching rows (no 1000-row truncation or MEDIUMTEXT loading)
        StringBuilder whereSql = new StringBuilder(" WHERE tenant_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(user.tenantId());
        if (!user.isAdmin()) {
            whereSql.append(" AND owner_user_id = ?");
            params.add(user.id());
        }
        if (direction != null && !direction.isBlank()) {
            whereSql.append(" AND direction = ?");
            params.add(direction.trim());
        }
        if (grade != null && !grade.isBlank()) {
            whereSql.append(" AND grade LIKE ?");
            params.add(grade.trim() + "%");
        }
        if (Boolean.TRUE.equals(markedValid)) {
            whereSql.append(" AND marked_valid = 1");
        }
        if (q != null && !q.isBlank()) {
            String like = "%" + q.trim() + "%";
            whereSql.append(" AND (phone LIKE ? OR customer_name LIKE ? OR call_uuid LIKE ? OR external_call_id LIKE ? OR remark LIKE ?)");
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
            params.add(like);
        }
        Map<String, Object> agg = jdbcTemplate.queryForMap(
                "SELECT COUNT(*) AS total, "
                        + "COALESCE(SUM(CASE WHEN answered_at IS NOT NULL OR duration_sec > 0 THEN 1 ELSE 0 END), 0) AS connected, "
                        + "COALESCE(SUM(CASE WHEN grade LIKE 'A%' OR grade LIKE 'B%' THEN 1 ELSE 0 END), 0) AS intentAb, "
                        + "COALESCE(SUM(CASE WHEN marked_valid = 1 THEN 1 ELSE 0 END), 0) AS validCount, "
                        + "COALESCE(SUM(CASE WHEN answered_at IS NOT NULL OR duration_sec > 0 THEN duration_sec ELSE 0 END), 0) AS sumDur "
                        + "FROM call_record" + whereSql,
                params.toArray()
        );
        long total = toLongVal(agg.get("total"));
        long connected = toLongVal(agg.get("connected"));
        long intentAB = toLongVal(agg.get("intentAb"));
        long validCnt = toLongVal(agg.get("validCount"));
        long sumDur = toLongVal(agg.get("sumDur"));
        int avgDur = connected > 0 ? (int) Math.round((double) sumDur / connected) : 0;
        double connectRate = total > 0 ? Math.round((connected * 1000.0) / total) / 10.0 : 0.0;

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", total);
        summary.put("connected", connected);
        summary.put("connectRate", connectRate);
        summary.put("intentAB", intentAB);
        summary.put("validCount", validCnt);
        summary.put("avgDurationSec", avgDur);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", items);
        result.put("summary", summary);
        result.put("total", total);
        result.put("page", safePage);
        result.put("pageSize", safeSize);
        return result;
    }

    public Map<String, Object> getRecordDetail(AuthUser user, String callUuid) {
        CallRecord r = requireRecordAccess(user, callUuid);
        Map<Long, String> scriptNames = loadScriptNames(user.tenantId());
        Map<Long, String> taskNames = loadTaskNames(user.tenantId());
        Map<String, Object> recView = toRecordSummary(r, scriptNames, taskNames);

        List<CallTurn> turns = turnMapper.selectList(new LambdaQueryWrapper<CallTurn>()
                .eq(CallTurn::getCallUuid, callUuid)
                .orderByAsc(CallTurn::getTurnSeq)
                .orderByAsc(CallTurn::getId));

        List<Map<String, Object>> turnViews = turns.stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("turnSeq", t.getTurnSeq());
            m.put("epochNo", t.getEpochNo());
            m.put("role", t.getRole());
            m.put("text", t.getTextContent());
            m.put("nodeId", t.getNodeId());
            m.put("nodeName", t.getNodeName());
            m.put("decisionTrace", parseJsonMap(t.getDecisionTraceJson()));
            m.put("createdAt", t.getCreatedAt() != null ? t.getCreatedAt().format(DT_FMT) : "");
            return m;
        }).toList();

        return Map.of("record", recView, "turns", turnViews);
    }

    public Map<String, Object> markRecordValid(AuthUser user, String callUuid, boolean valid) {
        CallRecord r = requireRecordAccess(user, callUuid);
        jdbcTemplate.update(
                "UPDATE call_record SET marked_valid = ? WHERE call_uuid = ? AND tenant_id = ?",
                valid ? 1 : 0, callUuid, user.tenantId()
        );
        liveCallService.syncMarkedValidInMemory(callUuid, valid);
        r.setMarkedValid(valid ? 1 : 0);
        return toRecordSummary(r, loadScriptNames(user.tenantId()), loadTaskNames(user.tenantId()));
    }

    public byte[] getRecordingAudio(AuthUser user, String callUuid) {
        return getRecordingAudioPayload(user, callUuid).bytes();
    }

    /**
     * Recording of a call, ready to be served to the user.
     *
     * Once the Chitu recording has been synced the record points at the remote file, which is fetched here on the
     * user's behalf (the browser never talks to the CTI host itself). Before that the voice runtime's own WAV is
     * served, which the runtime only keeps for about an hour.
     */
    public AudioPayload getRecordingAudioPayload(AuthUser user, String callUuid) {
        CallRecord r = requireRecordAccess(user, callUuid);
        String audioPath = r.getAudioPath() == null ? "" : r.getAudioPath().trim();
        String lowerAudioPath = audioPath.toLowerCase(Locale.ROOT);
        if (lowerAudioPath.startsWith("http://") || lowerAudioPath.startsWith("https://")) {
            return fetchRemoteRecording(audioPath);
        }
        try {
            return new AudioPayload(runtimeClient.fetchRecordingWav(callUuid), "audio/wav", "wav");
        } catch (BizException e) {
            if (e.getHttpStatus() == 404) {
                throw new BizException(404, "本地临时录音已过期，等待或未获取到赤兔录音");
            }
            throw e;
        }
    }

    private AudioPayload fetchRemoteRecording(String audioUrl) {
        // audio_path is proxied verbatim, so only an address on the configured recording host may be fetched
        if (!chituCtiClient.isAllowedRemoteRecordingUrl(audioUrl)) {
            log.warn("Refused to proxy a recording from outside the configured Chitu recording base");
            throw new BizException(502, "赤兔录音地址未通过安全校验，已拒绝播放");
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(audioUrl))
                .timeout(Duration.ofSeconds(REMOTE_RECORDING_TIMEOUT_SEC))
                .GET()
                .build();
        HttpResponse<InputStream> response;
        try {
            response = REMOTE_RECORDING_HTTP.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new BizException(502, "拉取赤兔录音被中断");
        } catch (Exception e) {
            log.warn("Chitu recording fetch failed: {}", e.getClass().getSimpleName());
            throw new BizException(502, "赤兔录音服务暂不可达，无法播放录音");
        }
        if (response.statusCode() != 200) {
            closeQuietly(response.body());
            throw new BizException(502, "赤兔录音服务返回 HTTP " + response.statusCode());
        }
        long declaredLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (declaredLength > MAX_REMOTE_RECORDING_BYTES) {
            closeQuietly(response.body());
            throw new BizException(502, "赤兔录音文件超过 50MB，无法播放");
        }
        // Reads at most one byte past the cap, so an oversized file is cut off instead of being buffered whole
        InputStream body = response.body();
        byte[] bytes;
        try {
            bytes = body.readNBytes((int) MAX_REMOTE_RECORDING_BYTES + 1);
        } catch (IOException ioe) {
            log.warn("Chitu recording read failed: {}", ioe.getClass().getSimpleName());
            throw new BizException(502, "读取赤兔录音失败，请稍后重试");
        } finally {
            closeQuietly(body);
        }
        if (bytes.length > MAX_REMOTE_RECORDING_BYTES) {
            throw new BizException(502, "赤兔录音文件超过 50MB，无法播放");
        }
        if (bytes.length == 0) {
            throw new BizException(404, "赤兔录音文件为空或尚未生成");
        }
        String contentType = resolveAudioContentType(response.headers().firstValue("Content-Type").orElse(""), audioUrl);
        return new AudioPayload(bytes, contentType, audioExtension(contentType));
    }

    /**
     * MIME type of a remote recording: what the server declared, as long as that is an audio type. Anything else,
     * such as a generic download type or an HTML error page, is not passed on to the browser as-is; the extension
     * of the address decides instead, and MP3 is assumed when neither says.
     */
    static String resolveAudioContentType(String declaredContentType, String audioUrl) {
        String declared = declaredAudioType(declaredContentType);
        if (!declared.isEmpty()) return declared;
        String path = audioUrl == null ? "" : audioUrl.toLowerCase(Locale.ROOT);
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        if (path.endsWith(".wav")) return "audio/wav";
        if (path.endsWith(".ogg")) return "audio/ogg";
        return "audio/mpeg";
    }

    /** The declared type reduced to a plain audio MIME type (aliases folded, parameters dropped), or "" if it is not audio. */
    private static String declaredAudioType(String contentType) {
        String mime = contentType == null ? "" : contentType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        if (mime.equals("audio/mp3") || mime.equals("audio/mpeg3") || mime.equals("audio/x-mpeg")) return "audio/mpeg";
        if (mime.equals("audio/x-wav") || mime.equals("audio/wave") || mime.equals("audio/vnd.wave")) return "audio/wav";
        if (mime.equals("application/ogg")) return "audio/ogg";
        return switch (mime) {
            case "audio/mpeg", "audio/wav", "audio/ogg", "audio/mp4", "audio/webm", "audio/aac", "audio/flac" -> mime;
            default -> "";
        };
    }

    static String audioExtension(String contentType) {
        return switch (contentType) {
            case "audio/wav" -> "wav";
            case "audio/ogg" -> "ogg";
            case "audio/mp4" -> "m4a";
            case "audio/webm" -> "webm";
            case "audio/aac" -> "aac";
            case "audio/flac" -> "flac";
            default -> "mp3";
        };
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // Nothing left to do: the response is being discarded anyway
        }
    }

    public String exportRecordsCsv(AuthUser user, String q, String grade, String direction, Boolean markedValid) {
        LambdaQueryWrapper<CallRecord> qw = buildFilterQuery(user, q, grade, direction, markedValid);
        qw.orderByDesc(CallRecord::getId).last("LIMIT 1000");
        List<CallRecord> rows = recordMapper.selectList(qw);
        Map<Long, String> scriptNames = loadScriptNames(user.tenantId());
        Map<Long, String> taskNames = loadTaskNames(user.tenantId());

        StringBuilder sb = new StringBuilder();
        sb.append('\uFEFF'); // UTF-8 BOM for Excel Chinese display
        sb.append("通话UUID,外部CallID,方向,号码,客户姓名,所属任务,关联话术,状态,结束原因,时长(秒),轮次,意向等级,有效客户,备注,发起时间\n");
        for (CallRecord r : rows) {
            sb.append(csvCell(r.getCallUuid())).append(',')
                    .append(csvCell(r.getExternalCallId())).append(',')
                    .append(csvCell("inbound".equals(r.getDirection()) ? "呼入" : "呼出")).append(',')
                    .append(csvCell(r.getPhone())).append(',')
                    .append(csvCell(r.getCustomerName())).append(',')
                    .append(csvCell(r.getTaskId() == null ? "即时通话" : taskNames.getOrDefault(r.getTaskId(), "任务#" + r.getTaskId()))).append(',')
                    .append(csvCell(r.getScriptId() == null ? "" : scriptNames.getOrDefault(r.getScriptId(), "话术#" + r.getScriptId()))).append(',')
                    .append(csvCell(displayCallStatus(r))).append(',')
                    .append(csvCell(r.getOutcome())).append(',')
                    .append(r.getDurationSec() == null ? 0 : r.getDurationSec()).append(',')
                    .append(r.getRounds() == null ? 0 : r.getRounds()).append(',')
                    .append(csvCell(r.getGrade())).append(',')
                    .append(r.getMarkedValid() != null && r.getMarkedValid() == 1 ? "是" : "否").append(',')
                    .append(csvCell(r.getRemark())).append(',')
                    .append(csvCell(r.getCreatedAt() != null ? r.getCreatedAt().format(DT_FMT) : ""))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * Real aggregated dashboard & 7-day call statistics (used by「我的主页」and「通话统计」).
     */
    public Map<String, Object> getDashboardStats(AuthUser user) {
        LocalDate today = LocalDate.now();
        LocalDate startDate = today.minusDays(6);
        LocalDateTime sevenDaysAgo = startDate.atStartOfDay();

        LambdaQueryWrapper<CallRecord> qw = new LambdaQueryWrapper<CallRecord>()
                .eq(CallRecord::getTenantId, user.tenantId())
                .ge(CallRecord::getCreatedAt, sevenDaysAgo);
        if (!user.isAdmin()) {
            qw.eq(CallRecord::getOwnerUserId, user.id());
        }
        List<CallRecord> recentCalls = recordMapper.selectList(qw);

        // Daily trend buckets (7 days)
        Map<LocalDate, int[]> daily = new LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            // [total, connected, intentAB, totalDurSec]
            daily.put(startDate.plusDays(i), new int[]{0, 0, 0, 0});
        }

        int todayTotal = 0;
        int todayConnected = 0;
        int todayAb = 0;
        Map<String, Integer> gradeBuckets = new LinkedHashMap<>();
        gradeBuckets.put("A类(较强)", 0);
        gradeBuckets.put("B类(一般)", 0);
        gradeBuckets.put("C类(很少)", 0);
        gradeBuckets.put("D类(需筛选)", 0);
        gradeBuckets.put("E类(需再次跟进)", 0);

        for (CallRecord r : recentCalls) {
            LocalDate d = r.getCreatedAt() != null ? r.getCreatedAt().toLocalDate() : today;
            boolean conn = isConnected(r);
            boolean ab = r.getGrade() != null && (r.getGrade().startsWith("A") || r.getGrade().startsWith("B"));
            int dur = r.getDurationSec() == null ? 0 : r.getDurationSec();

            int[] b = daily.get(d);
            if (b != null) {
                b[0]++;
                if (conn) {
                    b[1]++;
                    b[3] += dur;
                }
                if (ab) b[2]++;
            }
            if (d.equals(today)) {
                todayTotal++;
                if (conn) todayConnected++;
                if (ab) todayAb++;
            }
            String g = normalizeGradeBucket(r.getGrade());
            gradeBuckets.put(g, gradeBuckets.getOrDefault(g, 0) + 1);
        }

        List<Map<String, Object>> trend = new ArrayList<>();
        for (Map.Entry<LocalDate, int[]> e : daily.entrySet()) {
            int[] v = e.getValue();
            double rate = v[0] > 0 ? Math.round((v[1] * 1000.0) / v[0]) / 10.0 : 0.0;
            int avgDur = v[1] > 0 ? Math.round((float) v[3] / v[1]) : 0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", e.getKey().toString());
            row.put("label", e.getKey().format(MD_FMT));
            row.put("total", v[0]);
            row.put("connected", v[1]);
            row.put("connectRate", rate);
            row.put("avgDurationSec", avgDur);
            row.put("intentAB", v[2]);
            trend.add(row);
        }

        int totalGradeCount = Math.max(1, recentCalls.size());
        Map<String, String> colors = Map.of(
                "A类(较强)", "#16a34a",
                "B类(一般)", "#2563eb",
                "C类(很少)", "#d97706",
                "D类(需筛选)", "#dc2626",
                "E类(需再次跟进)", "#64748b"
        );
        List<Map<String, Object>> intentStats = new ArrayList<>();
        for (Map.Entry<String, Integer> e : gradeBuckets.entrySet()) {
            int cnt = e.getValue();
            int pct = recentCalls.isEmpty() ? 0 : (int) Math.round((cnt * 100.0) / totalGradeCount);
            intentStats.add(Map.of(
                    "name", e.getKey(),
                    "count", cnt,
                    "pct", pct,
                    "color", colors.getOrDefault(e.getKey(), "#64748b")
            ));
        }

        // Tasks & Lines
        LambdaQueryWrapper<DialTask> tqw = new LambdaQueryWrapper<DialTask>()
                .eq(DialTask::getTenantId, user.tenantId())
                .orderByDesc(DialTask::getId);
        if (!user.isAdmin()) tqw.eq(DialTask::getOwnerUserId, user.id());
        List<DialTask> tasks = taskMapper.selectList(tqw);
        Map<Long, String> scriptNames = loadScriptNames(user.tenantId());
        long runningTasks = tasks.stream().filter(t -> "running".equals(t.getStatus())).count();
        List<Map<String, Object>> taskSummaries = tasks.stream().limit(8).map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.getId());
            m.put("name", t.getName());
            m.put("scriptId", t.getScriptId());
            m.put("script", scriptNames.getOrDefault(t.getScriptId(), "话术#" + t.getScriptId()));
            m.put("concurrency", t.getConcurrency());
            m.put("done", t.getDoneCount() == null ? 0 : t.getDoneCount());
            m.put("total", t.getTotalCount() == null ? 0 : t.getTotalCount());
            m.put("intentAB", t.getIntentAbCount() == null ? 0 : t.getIntentAbCount());
            m.put("status", t.getStatus());
            return m;
        }).toList();

        List<SipLine> enabledLines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getTenantId, user.tenantId())
                .eq(SipLine::getEnabled, 1));
        int capacity = enabledLines.stream().mapToInt(l -> l.getConcurrencyLimit() == null ? 1 : l.getConcurrencyLimit()).sum();
        int activeCalls = liveCallService.countActiveCallsForUser(user);

        long pendingReminders = reminderMapper.selectCount(new LambdaQueryWrapper<CrmWorkReminder>()
                .eq(CrmWorkReminder::getTenantId, user.tenantId())
                .eq(CrmWorkReminder::getOwnerUserId, user.id())
                .eq(CrmWorkReminder::getStatus, "pending"));

        double todayConnectRate = todayTotal > 0 ? Math.round((todayConnected * 1000.0) / todayTotal) / 10.0 : 0.0;
        double todayAbRate = todayConnected > 0 ? Math.round((todayAb * 1000.0) / todayConnected) / 10.0 : 0.0;

        Map<String, Object> kpi = new LinkedHashMap<>();
        kpi.put("todayTotal", todayTotal);
        kpi.put("todayConnected", todayConnected);
        kpi.put("todayConnectRate", todayConnectRate);
        kpi.put("todayIntentAB", todayAb);
        kpi.put("todayAbRate", todayAbRate);
        kpi.put("runningTasks", runningTasks);
        kpi.put("activeCalls", activeCalls);
        kpi.put("lineCapacity", capacity);
        kpi.put("pendingReminders", pendingReminders);
        kpi.put("sevenDayTotal", recentCalls.size());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kpi", kpi);
        out.put("trend", trend);
        out.put("intentStats", intentStats);
        out.put("tasks", taskSummaries);
        return out;
    }

    private LambdaQueryWrapper<CallRecord> buildFilterQuery(
            AuthUser user, String q, String grade, String direction, Boolean markedValid
    ) {
        LambdaQueryWrapper<CallRecord> qw = new LambdaQueryWrapper<CallRecord>()
                .eq(CallRecord::getTenantId, user.tenantId());
        if (!user.isAdmin()) {
            qw.eq(CallRecord::getOwnerUserId, user.id());
        }
        if (direction != null && !direction.isBlank()) {
            qw.eq(CallRecord::getDirection, direction.trim());
        }
        if (grade != null && !grade.isBlank()) {
            qw.likeRight(CallRecord::getGrade, grade.trim());
        }
        if (Boolean.TRUE.equals(markedValid)) {
            qw.eq(CallRecord::getMarkedValid, 1);
        }
        if (q != null && !q.isBlank()) {
            String t = q.trim();
            qw.and(w -> w.like(CallRecord::getPhone, t)
                    .or().like(CallRecord::getCustomerName, t)
                    .or().like(CallRecord::getCallUuid, t)
                    .or().like(CallRecord::getExternalCallId, t)
                    .or().like(CallRecord::getRemark, t));
        }
        return qw;
    }

    private CallRecord requireRecordAccess(AuthUser user, String callUuid) {
        CallRecord r = recordMapper.selectOne(new LambdaQueryWrapper<CallRecord>()
                .eq(CallRecord::getCallUuid, callUuid));
        if (r == null || !Objects.equals(r.getTenantId(), user.tenantId())) {
            throw new BizException(404, "通话记录不存在");
        }
        if (!user.isAdmin() && !Objects.equals(r.getOwnerUserId(), user.id())) {
            throw new BizException(403, "无权查看他人通话记录");
        }
        return r;
    }

    private Map<String, Object> toRecordSummary(CallRecord r, Map<Long, String> scriptNames, Map<Long, String> taskNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("callUuid", r.getCallUuid());
        m.put("externalCallId", r.getExternalCallId() == null ? "" : r.getExternalCallId());
        m.put("direction", r.getDirection());
        m.put("phone", r.getPhone());
        m.put("customerName", r.getCustomerName());
        m.put("taskId", r.getTaskId());
        m.put("taskName", r.getTaskId() == null
                ? ("inbound".equals(r.getDirection()) ? "呼入接待" : "即时外呼")
                : taskNames.getOrDefault(r.getTaskId(), "任务#" + r.getTaskId()));
        m.put("scriptId", r.getScriptId());
        m.put("scriptName", r.getScriptId() == null ? "默认话术" : scriptNames.getOrDefault(r.getScriptId(), "话术#" + r.getScriptId()));
        m.put("status", r.getStatus());
        m.put("statusLabel", displayCallStatus(r));
        m.put("outcome", r.getOutcome());
        m.put("durationSec", r.getDurationSec() == null ? 0 : r.getDurationSec());
        m.put("rounds", r.getRounds() == null ? 0 : r.getRounds());
        m.put("grade", r.getGrade() == null || r.getGrade().isBlank() ? "C类(很少)" : r.getGrade());
        m.put("tags", parseJsonStringList(r.getTagsJson()));
        m.put("markedValid", r.getMarkedValid() != null && r.getMarkedValid() == 1);
        m.put("remark", r.getRemark() == null ? "" : r.getRemark());
        boolean hasAudio = r.getAudioPath() != null && !r.getAudioPath().isBlank();
        m.put("audioPath", hasAudio ? r.getAudioPath() : "");
        m.put("hasAudio", hasAudio);
        m.put("createdAt", r.getCreatedAt() != null ? r.getCreatedAt().format(DT_FMT) : "");
        m.put("answeredAt", r.getAnsweredAt() != null ? r.getAnsweredAt().format(DT_FMT) : "");
        m.put("endedAt", r.getEndedAt() != null ? r.getEndedAt().format(DT_FMT) : "");
        return m;
    }

    private boolean isConnected(CallRecord r) {
        if (r.getAnsweredAt() != null) return true;
        return r.getRounds() != null && r.getRounds() > 0;
    }

    private String displayCallStatus(CallRecord r) {
        if ("talking".equals(r.getStatus())) return "通话中";
        if ("ringing".equals(r.getStatus())) return "振铃中";
        if (isConnected(r)) return "已接通";
        return "未接通";
    }

    private String normalizeGradeBucket(String raw) {
        if (raw == null || raw.isBlank()) return "C类(很少)";
        if (raw.startsWith("A")) return "A类(较强)";
        if (raw.startsWith("B")) return "B类(一般)";
        if (raw.startsWith("D")) return "D类(需筛选)";
        if (raw.startsWith("E")) return "E类(需再次跟进)";
        return "C类(很少)";
    }

    private Map<Long, String> loadScriptNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().eq(BotScript::getTenantId, tenantId))
                .forEach(s -> m.put(s.getId(), s.getName()));
        return m;
    }

    private Map<Long, String> loadTaskNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        taskMapper.selectList(new LambdaQueryWrapper<DialTask>().eq(DialTask::getTenantId, tenantId))
                .forEach(t -> m.put(t.getId(), t.getName()));
        return m;
    }

    private Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return null;
        }
    }

    private List<String> parseJsonStringList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String csvCell(String raw) {
        String s = raw == null ? "" : raw;
        String trimmedStart = s.stripLeading();
        // Guard against Excel formula injection (including leading whitespace + formula chars)
        if (!trimmedStart.isEmpty() && "=+-@\t\r\n".indexOf(trimmedStart.charAt(0)) >= 0) {
            s = "'" + s;
        }
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private long toLongVal(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }
}
