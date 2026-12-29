package com.aicall.module.dial.service;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.bridge.InfraSyncService;
import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.CallBlacklist;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.CallBlacklistMapper;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.bot.service.BotScriptService;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.DialLeadMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.aicall.module.integration.entity.UserPushConfig;
import com.aicall.module.integration.mapper.UserPushConfigMapper;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class DialService {
    private static final Logger log = LoggerFactory.getLogger(DialService.class);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern PHONE_CLEAN_RE = Pattern.compile("[^0-9+]");
    private static final int MAX_IMPORT_LINES = 5000;
    private static final int INFRA_FAILURE_PAUSE_THRESHOLD = 3;
    private final ReentrantLock dispatchLock = new ReentrantLock();
    private final AtomicInteger roundRobinCursor = new AtomicInteger(0);
    private final Map<Long, AtomicInteger> consecutiveInfraFailures = new ConcurrentHashMap<>();

    private final DialTaskMapper taskMapper;
    private final DialLeadMapper leadMapper;
    private final BotScriptMapper scriptMapper;
    private final SipLineMapper lineMapper;
    private final SysUserMapper userMapper;
    private final CallBlacklistMapper blacklistMapper;
    private final UserPushConfigMapper pushConfigMapper;
    private final BotScriptService botScriptService;
    private final InfraSyncService infraSyncService;
    private final LiveCallService liveCallService;
    private final VoiceRuntimeClient runtimeClient;
    private final ChituCtiClient chituCtiClient;
    private final AuditLogService auditLogService;
    private final TenantService tenantService;
    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final Executor dialDispatchExecutor;
    private final ExternalBlacklistService externalBlacklistService;

    /** 通过第一遍校验、待查黑名单后写入的候选名单行 */
    private record LeadCandidate(String phone, String name, String company) {}

    public DialService(
            DialTaskMapper taskMapper,
            DialLeadMapper leadMapper,
            BotScriptMapper scriptMapper,
            SipLineMapper lineMapper,
            SysUserMapper userMapper,
            CallBlacklistMapper blacklistMapper,
            UserPushConfigMapper pushConfigMapper,
            BotScriptService botScriptService,
            InfraSyncService infraSyncService,
            LiveCallService liveCallService,
            VoiceRuntimeClient runtimeClient,
            ChituCtiClient chituCtiClient,
            AuditLogService auditLogService,
            TenantService tenantService,
            JdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            @Qualifier("dialDispatchExecutor") Executor dialDispatchExecutor,
            ExternalBlacklistService externalBlacklistService
    ) {
        this.taskMapper = taskMapper;
        this.leadMapper = leadMapper;
        this.scriptMapper = scriptMapper;
        this.lineMapper = lineMapper;
        this.userMapper = userMapper;
        this.blacklistMapper = blacklistMapper;
        this.pushConfigMapper = pushConfigMapper;
        this.botScriptService = botScriptService;
        this.infraSyncService = infraSyncService;
        this.liveCallService = liveCallService;
        this.runtimeClient = runtimeClient;
        this.chituCtiClient = chituCtiClient;
        this.auditLogService = auditLogService;
        this.tenantService = tenantService;
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.dialDispatchExecutor = dialDispatchExecutor;
        this.externalBlacklistService = externalBlacklistService;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recoverOrphanedCallingLeadsOnStartup() {
        try {
            LocalDateTime now = LocalDateTime.now();
            int resetLeads = jdbcTemplate.update(
                    "UPDATE dial_lead SET status = 'pending', updated_at = ? WHERE status = 'calling'",
                    now
            );
            int closedRecords = jdbcTemplate.update(
                    "UPDATE call_record SET status = 'ended', outcome = '服务重启中断', ended_at = ? "
                            + "WHERE status IN ('ringing', 'talking') AND ended_at IS NULL",
                    now
            );
            if (resetLeads > 0 || closedRecords > 0) {
                log.info("Startup recovery reset {} orphaned calling leads and {} open call records", resetLeads, closedRecords);
            }
        } catch (Exception e) {
            log.warn("Startup orphaned calling lead recovery skipped: {}", e.getMessage());
        }
    }

    private void requireTenantActive(Long tenantId) {
        SysTenant tenant = tenantService.findByIdCached(tenantId);
        if (!tenantService.isTenantActive(tenant)) {
            throw new BizException(403, "当前企业租户已停用或服务已到期，无法发起或启动外呼任务");
        }
    }

    // ==================== Leads (名单数据) ====================

    public Map<String, Object> listLeads(AuthUser user, Long taskId, String status, String q) {
        List<Long> ownedTaskIds = null;
        if (!user.isAdmin()) {
            ownedTaskIds = taskMapper.selectList(new LambdaQueryWrapper<DialTask>()
                            .eq(DialTask::getTenantId, user.tenantId())
                            .eq(DialTask::getOwnerUserId, user.id()))
                    .stream().map(DialTask::getId).toList();
            if (taskId != null && taskId > 0 && !ownedTaskIds.contains(taskId)) {
                throw new BizException(403, "无权查看他人任务的名单数据");
            }
            if (ownedTaskIds.isEmpty()) {
                return Map.of("leads", List.of(), "batches", List.of());
            }
        }

        LambdaQueryWrapper<DialLead> qw = new LambdaQueryWrapper<DialLead>()
                .eq(DialLead::getTenantId, user.tenantId())
                .orderByDesc(DialLead::getId);
        if (ownedTaskIds != null) {
            qw.in(DialLead::getTaskId, ownedTaskIds);
        }
        if (taskId != null && taskId > 0) qw.eq(DialLead::getTaskId, taskId);
        if (status != null && !status.isBlank()) qw.eq(DialLead::getStatus, status.trim());
        if (q != null && !q.isBlank()) {
            String t = q.trim();
            qw.and(w -> w.like(DialLead::getPhone, t).or().like(DialLead::getCustomerName, t).or().like(DialLead::getBatchNo, t));
        }
        qw.last("LIMIT 200");
        List<DialLead> rows = leadMapper.selectList(qw);
        Map<Long, String> taskNames = loadTaskNames(user.tenantId());

        List<Map<String, Object>> leadViews = rows.stream().map(l -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", l.getId());
            m.put("taskId", l.getTaskId());
            m.put("taskName", l.getTaskId() == null ? "未绑定任务" : taskNames.getOrDefault(l.getTaskId(), "任务#" + l.getTaskId()));
            m.put("batchNo", l.getBatchNo());
            m.put("phone", l.getPhone());
            m.put("customerName", l.getCustomerName());
            m.put("varsJson", l.getVarsJson());
            m.put("status", l.getStatus());
            m.put("retryCount", l.getRetryCount() == null ? 0 : l.getRetryCount());
            m.put("nextRetryAt", l.getNextRetryAt() != null ? l.getNextRetryAt().format(FMT) : "");
            m.put("lastCallUuid", l.getLastCallUuid());
            m.put("createdAt", l.getCreatedAt() != null ? l.getCreatedAt().format(FMT) : "");
            return m;
        }).toList();

        // Batch summary aggregation strictly scoped by user ownership for non-admin
        List<Map<String, Object>> batches;
        if (ownedTaskIds != null) {
            String placeholders = ownedTaskIds.stream().map(id -> "?").collect(Collectors.joining(","));
            List<Object> params = new ArrayList<>();
            params.add(user.tenantId());
            params.addAll(ownedTaskIds);
            batches = jdbcTemplate.queryForList(
                    "SELECT batch_no AS batchNo, task_id AS taskId, COUNT(*) AS total, "
                            + "SUM(CASE WHEN status = 'pending' THEN 1 ELSE 0 END) AS pending, "
                            + "SUM(CASE WHEN status = 'pending' AND (retry_count > 0 OR next_retry_at IS NOT NULL) THEN 1 ELSE 0 END) AS retrying, "
                            + "SUM(CASE WHEN status = 'done' THEN 1 ELSE 0 END) AS done, "
                            + "SUM(CASE WHEN status = 'blocked_blacklist' THEN 1 ELSE 0 END) AS blocked, "
                            + "MAX(created_at) AS createdAt "
                            + "FROM dial_lead WHERE tenant_id = ? AND task_id IN (" + placeholders + ") "
                            + "GROUP BY batch_no, task_id ORDER BY MAX(id) DESC LIMIT 30",
                    params.toArray()
            );
        } else {
            batches = jdbcTemplate.queryForList(
                    "SELECT batch_no AS batchNo, task_id AS taskId, COUNT(*) AS total, "
                            + "SUM(CASE WHEN status = 'pending' THEN 1 ELSE 0 END) AS pending, "
                            + "SUM(CASE WHEN status = 'pending' AND (retry_count > 0 OR next_retry_at IS NOT NULL) THEN 1 ELSE 0 END) AS retrying, "
                            + "SUM(CASE WHEN status = 'done' THEN 1 ELSE 0 END) AS done, "
                            + "SUM(CASE WHEN status = 'blocked_blacklist' THEN 1 ELSE 0 END) AS blocked, "
                            + "MAX(created_at) AS createdAt "
                            + "FROM dial_lead WHERE tenant_id = ? GROUP BY batch_no, task_id ORDER BY MAX(id) DESC LIMIT 30",
                    user.tenantId()
            );
        }
        for (Map<String, Object> b : batches) {
            Object tid = b.get("taskId");
            Long tidLong = tid instanceof Number n ? n.longValue() : null;
            b.put("taskName", tidLong == null ? "未绑定任务" : taskNames.getOrDefault(tidLong, "任务#" + tidLong));
        }

        return Map.of("leads", leadViews, "batches", batches);
    }

    @Transactional
    public Map<String, Object> importLeads(AuthUser user, Long taskId, String batchNo, String rawText) {
        if (rawText == null || rawText.isBlank()) {
            throw new BizException(422, "请粘贴或上传至少一条客户号码数据");
        }
        if (taskId != null && taskId > 0) {
            requireTaskWritable(user, taskId);
        } else if (!user.isAdmin()) {
            throw new BizException(422, "普通坐席导入名单必须绑定本人名下的外呼任务");
        }
        String batch = (batchNo == null || batchNo.isBlank())
                ? "BATCH-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMdd-HHmm"))
                : batchNo.trim();
        if (batch.length() > 64) batch = batch.substring(0, 64);

        String[] lines = rawText.split("\\r?\\n");
        if (lines.length > MAX_IMPORT_LINES) {
            throw new BizException(422, "单次导入最多支持 " + MAX_IMPORT_LINES + " 行号码");
        }

        Set<String> activeBlacklist = loadActiveBlacklistSet(user.tenantId());
        Set<String> existingInTask = new HashSet<>();
        if (taskId != null && taskId > 0) {
            leadMapper.selectList(new LambdaQueryWrapper<DialLead>()
                            .eq(DialLead::getTenantId, user.tenantId())
                            .eq(DialLead::getTaskId, taskId))
                    .forEach(l -> existingInTask.add(l.getPhone()));
        }

        int imported = 0;
        int duplicateSkipped = 0;
        int blacklistBlocked = 0;
        int externalBlacklistBlocked = 0;
        int invalidSkipped = 0;
        Set<String> seenInBatch = new HashSet<>();

        // Pass 1: validate + dedupe, collecting the rows that may be written
        List<LeadCandidate> candidates = new ArrayList<>();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String[] cols = trimmed.split("[,，\\t]", -1);
            String phone = PHONE_CLEAN_RE.matcher(cols[0].trim()).replaceAll("");
            if (phone.length() < 5 || phone.length() > 20) {
                invalidSkipped++;
                continue;
            }
            if (!seenInBatch.add(phone) || existingInTask.contains(phone)) {
                duplicateSkipped++;
                continue;
            }
            String name = cols.length >= 2 && !cols[1].trim().isEmpty() ? cols[1].trim() : ("客户" + phone.substring(Math.max(0, phone.length() - 4)));
            if (name.length() > 64) name = name.substring(0, 64);
            String company = cols.length >= 3 ? cols[2].trim() : "";
            candidates.add(new LeadCandidate(phone, name, company));
        }

        // Pass 2: one batched lookup against the external (replica) blacklist, keyed by the original phone
        List<String> candidatePhones = candidates.stream().map(LeadCandidate::phone).toList();
        Map<String, ExternalBlacklistService.ExternalBlacklistHit> externalHits =
                externalBlacklistService.findBlacklisted(candidatePhones);

        // Pass 3: write. blacklistBlocked counts every blocked lead (local + external);
        // externalBlacklistBlocked counts leads the external lookup blocked, including ones also in the local blacklist.
        for (LeadCandidate c : candidates) {
            boolean inLocal = activeBlacklist.contains(c.phone());
            ExternalBlacklistService.ExternalBlacklistHit extHit = externalHits.get(c.phone());
            boolean blacklisted = inLocal || extHit != null;

            Map<String, Object> vars = new LinkedHashMap<>();
            vars.put("company", c.company());
            vars.put("name", c.name());
            if (extHit != null) {
                vars.put("blacklistSource", "external");
                vars.put("blacklistSid", extHit.sid());
                vars.put("blacklistType", extHit.type());
            }

            DialLead lead = new DialLead();
            lead.setTenantId(user.tenantId());
            lead.setTaskId(taskId != null && taskId > 0 ? taskId : null);
            lead.setBatchNo(batch);
            lead.setPhone(c.phone());
            lead.setCustomerName(c.name());
            lead.setVarsJson(toJson(vars));
            lead.setStatus(blacklisted ? "blocked_blacklist" : "pending");
            lead.setRetryCount(0);
            lead.setLastCallUuid("");
            lead.setCreatedAt(LocalDateTime.now());
            lead.setUpdatedAt(LocalDateTime.now());
            leadMapper.insert(lead);
            if (blacklisted) blacklistBlocked++;
            else imported++;
            if (extHit != null) externalBlacklistBlocked++;
        }

        if (taskId != null && taskId > 0) {
            recalcTaskTotal(taskId);
        }
        auditLogService.record(user.username(), "DIAL_LEAD_IMPORT", "dial_lead", batch,
                "导入名单 " + imported + " 条（去重 " + duplicateSkipped + " / 黑名单拦截 " + blacklistBlocked
                        + "，其中从库黑名单命中 " + externalBlacklistBlocked + "）");
        return Map.of(
                "batchNo", batch,
                "imported", imported,
                "duplicateSkipped", duplicateSkipped,
                "blacklistBlocked", blacklistBlocked,
                "externalBlacklistBlocked", externalBlacklistBlocked,
                "invalidSkipped", invalidSkipped
        );
    }

    @Transactional
    public void deleteLead(AuthUser user, Long leadId) {
        DialLead l = leadMapper.selectById(leadId);
        if (l == null || !Objects.equals(l.getTenantId(), user.tenantId())) {
            throw new BizException(404, "名单记录不存在");
        }
        if ("calling".equals(l.getStatus())) {
            throw new BizException(422, "正在呼叫中的号码不可删除");
        }
        if (l.getTaskId() != null) {
            requireTaskWritable(user, l.getTaskId());
        } else if (!user.isAdmin()) {
            throw new BizException(403, "仅管理员可删除未归属任务的公共名单");
        }
        leadMapper.deleteById(leadId);
        if (l.getTaskId() != null) recalcTaskTotal(l.getTaskId());
    }

    @Transactional
    public Map<String, Object> bindBatchToTask(AuthUser user, String batchNo, Long taskId) {
        if (!user.isAdmin()) {
            throw new BizException(403, "仅管理员可分配未归属任务的公共名单批次");
        }
        String cleanBatch = batchNo == null ? "" : batchNo.trim();
        if (cleanBatch.isEmpty()) {
            throw new BizException(422, "请指定要绑定的名单批次编号");
        }
        if (taskId == null || taskId <= 0) {
            throw new BizException(422, "请选择要绑定的目标外呼任务");
        }
        DialTask target = requireTaskWritable(user, taskId);

        List<DialLead> unbound = leadMapper.selectList(new LambdaQueryWrapper<DialLead>()
                .eq(DialLead::getTenantId, user.tenantId())
                .eq(DialLead::getBatchNo, cleanBatch)
                .isNull(DialLead::getTaskId)
                .eq(DialLead::getStatus, "pending")
                .orderByAsc(DialLead::getId));
        if (unbound.isEmpty()) {
            throw new BizException(422, "该批次下没有可绑定的未归属待呼号码");
        }

        Set<String> existingPhones = new HashSet<>();
        leadMapper.selectList(new LambdaQueryWrapper<DialLead>()
                        .eq(DialLead::getTenantId, user.tenantId())
                        .eq(DialLead::getTaskId, taskId))
                .forEach(l -> existingPhones.add(l.getPhone()));

        int bound = 0;
        int duplicateSkipped = 0;
        LocalDateTime now = LocalDateTime.now();
        for (DialLead lead : unbound) {
            if (!existingPhones.add(lead.getPhone())) {
                duplicateSkipped++;
                continue;
            }
            int updated = jdbcTemplate.update(
                    "UPDATE dial_lead SET task_id = ?, updated_at = ? WHERE id = ? AND tenant_id = ? AND task_id IS NULL AND status = 'pending'",
                    taskId, now, lead.getId(), user.tenantId()
            );
            if (updated > 0) bound++;
        }
        recalcTaskTotal(taskId);
        auditLogService.record(user.username(), "DIAL_BATCH_BIND", "dial_task", String.valueOf(taskId),
                "批次 " + cleanBatch + " 绑定至任务「" + target.getName() + "」：成功 " + bound + " 条，去重跳过 " + duplicateSkipped + " 条");
        return Map.of(
                "batchNo", cleanBatch,
                "taskId", taskId,
                "bound", bound,
                "duplicateSkipped", duplicateSkipped
        );
    }

    // ==================== Tasks (多任务呼叫) ====================

    public Map<String, Object> listTasksWithOptions(AuthUser user) {
        LambdaQueryWrapper<DialTask> qw = new LambdaQueryWrapper<DialTask>()
                .eq(DialTask::getTenantId, user.tenantId())
                .orderByDesc(DialTask::getId);
        if (!user.isAdmin()) {
            qw.eq(DialTask::getOwnerUserId, user.id());
        }
        List<DialTask> tasks = taskMapper.selectList(qw);
        Map<Long, String> scriptNames = new HashMap<>();
        List<Map<String, Object>> scriptOptions = new ArrayList<>();
        for (BotScript s : scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, user.tenantId()).orderByDesc(BotScript::getEnabled).orderByAsc(BotScript::getId))) {
            scriptNames.put(s.getId(), s.getName());
            scriptOptions.add(Map.of("id", s.getId(), "name", s.getName(), "enabled", s.getEnabled() != null && s.getEnabled() == 1));
        }

        Map<Long, String> userNames = loadUserNames(user.tenantId());
        Map<String, Object> runtimeLineStatus = runtimeClient.getLinesStatusSafe();
        Map<Long, String> lineNames = new HashMap<>();
        List<Map<String, Object>> lineOptions = new ArrayList<>();
        Long recommendedSipLineId = null;
        Long recommendedChituLineId = null;
        for (SipLine l : lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getTenantId, user.tenantId()).orderByAsc(SipLine::getId))) {
            lineNames.put(l.getId(), l.getName());
            String mode = LiveCallService.normalizeDialMode(l.getDialMode());
            boolean enabled = l.getEnabled() != null && l.getEnabled() == 1;
            boolean registered = extractLineRegistered(runtimeLineStatus, l.getId());
            Map<String, Object> opt = new LinkedHashMap<>();
            opt.put("id", l.getId());
            opt.put("name", l.getName());
            opt.put("enabled", enabled);
            opt.put("dialMode", mode);
            opt.put("ownerUserId", l.getOwnerUserId());
            opt.put("ownerName", l.getOwnerUserId() == null ? "公共线路" : userNames.getOrDefault(l.getOwnerUserId(), "坐席#" + l.getOwnerUserId()));
            opt.put("registered", registered);
            opt.put("concurrencyLimit", "sip_rtp".equals(mode) ? 1
                    : (l.getConcurrencyLimit() == null ? 1 : l.getConcurrencyLimit()));
            opt.put("mediaTransport", l.getMediaTransport());
            lineOptions.add(opt);

            if (enabled && Objects.equals(l.getOwnerUserId(), user.id())) {
                if ("sip_rtp".equals(mode) && recommendedSipLineId == null) {
                    recommendedSipLineId = l.getId();
                } else if ("chitu_ws".equals(mode) && recommendedChituLineId == null) {
                    recommendedChituLineId = l.getId();
                }
            }
        }
        Long recommendedLineId = recommendedSipLineId != null ? recommendedSipLineId : recommendedChituLineId;

        List<Map<String, Object>> taskViews = tasks.stream().map(t -> toTaskView(t, scriptNames, lineNames, userNames)).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tasks", taskViews);
        result.put("scripts", scriptOptions);
        result.put("lines", lineOptions);
        result.put("recommendedLineId", recommendedLineId);
        result.put("tenantMaxConcurrency", tenantService.getMaxConcurrency(user.tenantId()));
        result.put("tenantActiveCalls", liveCallService.countActiveCallsTotal(user.tenantId()));
        return result;
    }

    @Transactional
    public Map<String, Object> createTask(AuthUser user, Map<String, Object> body) {
        requireTenantActive(user.tenantId());
        String name = str(body.get("name"), "");
        if (name.isEmpty() || name.length() > 128) {
            throw new BizException(422, "任务名称不能为空且不超过 128 字符");
        }
        Long scriptId = toLong(body.get("scriptId"));
        if (scriptId == null) throw new BizException(422, "请选择关联话术");
        BotScript script = scriptMapper.selectById(scriptId);
        if (script == null || !Objects.equals(script.getTenantId(), user.tenantId())) {
            throw new BizException(422, "所选话术不存在");
        }

        Long ownerUserId = user.id();
        if (user.isAdmin()) {
            Long reqOwner = toLong(body.get("ownerUserId"));
            if (reqOwner != null && reqOwner > 0) {
                SysUser targetOwner = userMapper.selectById(reqOwner);
                if (targetOwner == null || !Objects.equals(targetOwner.getTenantId(), user.tenantId())) {
                    throw new BizException(422, "指定的归属坐席不存在");
                }
                ownerUserId = reqOwner;
            }
        }

        Long lineId = toLong(body.get("lineId"));
        SipLine line = null;
        if (lineId != null && lineId > 0) {
            line = lineMapper.selectById(lineId);
            if (line == null || !Objects.equals(line.getTenantId(), user.tenantId())) {
                throw new BizException(422, "所选外呼线路不存在");
            }
        } else {
            line = resolveDefaultRealLineForOwner(user.tenantId(), ownerUserId);
            lineId = line != null ? line.getId() : null;
        }

        int tenantMaxConcurrency = tenantService.getMaxConcurrency(user.tenantId());
        int requestedConcurrency = toInt(body.get("concurrency"), 1);
        if (requestedConcurrency > tenantMaxConcurrency) {
            throw new BizException(422, "任务并发数超过当前企业租户上限（" + tenantMaxConcurrency + " 路）");
        }
        int concurrency = Math.max(1, Math.min(requestedConcurrency, Math.min(50, tenantMaxConcurrency)));
        if (line != null && "sip_rtp".equals(LiveCallService.normalizeDialMode(line.getDialMode()))) {
            concurrency = 1;
        }

        String scheduleStart = normalizeHm(str(body.get("scheduleStart"), "08:30"), "08:30");
        String scheduleEnd = normalizeHm(str(body.get("scheduleEnd"), "21:00"), "21:00");
        int maxRetry = Math.max(0, Math.min(5, toInt(body.get("maxRetry"), 1)));
        int retryIntervalMin = Math.max(1, Math.min(1440, toInt(body.get("retryIntervalMin"), 30)));

        DialTask t = new DialTask();
        t.setTenantId(user.tenantId());
        t.setOwnerUserId(ownerUserId);
        t.setName(name);
        t.setScriptId(scriptId);
        t.setLineId(lineId);
        t.setStatus("paused");
        t.setPauseReason("");
        t.setConcurrency(concurrency);
        t.setScheduleJson(toJson(Map.of("start", scheduleStart, "end", scheduleEnd)));
        t.setRetryJson(toJson(Map.of("maxRetry", maxRetry, "intervalMin", retryIntervalMin)));
        t.setTotalCount(0);
        t.setDoneCount(0);
        t.setConnectedCount(0);
        t.setIntentAbCount(0);
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        taskMapper.insert(t);

        String initialLeads = str(body.get("initialLeadsText"), "");
        Map<String, Object> importSummary = null;
        if (!initialLeads.isEmpty()) {
            importSummary = importLeads(user, t.getId(), "TASK-" + t.getId(), initialLeads);
            t = taskMapper.selectById(t.getId());
        }
        String bindBatchNo = str(body.get("bindBatchNo"), "");
        Map<String, Object> bindSummary = null;
        if (!bindBatchNo.isEmpty()) {
            bindSummary = bindBatchToTask(user, bindBatchNo, t.getId());
            t = taskMapper.selectById(t.getId());
        }

        auditLogService.record(user.username(), "DIAL_TASK_CREATE", "dial_task", String.valueOf(t.getId()), "新建外呼任务 " + name);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("task", toTaskView(t, Map.of(scriptId, script.getName()),
                line != null ? Map.of(lineId, line.getName()) : Map.of(), loadUserNames(user.tenantId())));
        if (importSummary != null) out.put("importSummary", importSummary);
        if (bindSummary != null) out.put("bindSummary", bindSummary);
        return out;
    }

    public Map<String, Object> setTaskStatus(AuthUser user, Long taskId, String status) {
        DialTask t = requireTaskWritable(user, taskId);
        if (!"running".equals(status) && !"paused".equals(status)) {
            throw new BizException(422, "仅支持 running 或 paused 状态");
        }
        if ("running".equals(status)) {
            requireTenantActive(user.tenantId());
            long pending = leadMapper.selectCount(new LambdaQueryWrapper<DialLead>()
                    .eq(DialLead::getTaskId, taskId)
                    .eq(DialLead::getStatus, "pending"));
            if (pending == 0) {
                throw new BizException(422, "该任务暂无待呼叫号码，请先导入名单数据");
            }
            if (t.getLineId() != null) {
                SipLine line = lineMapper.selectById(t.getLineId());
                if (line == null || line.getEnabled() == null || line.getEnabled() == 0) {
                    throw new BizException(422, "该任务绑定的外呼线路已停用，请先在线路管理中启用");
                }
                if ("sip_rtp".equals(LiveCallService.normalizeDialMode(line.getDialMode()))) {
                    Map<String, Object> statusMap = runtimeClient.getLinesStatusSafe();
                    if (!statusMap.isEmpty() && statusMap.containsKey(String.valueOf(line.getId()))
                            && !extractLineRegistered(statusMap, line.getId())) {
                        throw new BizException(422, "所选 SIP 线路「" + line.getName() + "」尚未注册成功，请先在线路管理中确认注册状态");
                    }
                }
            }
        }
        consecutiveInfraFailures.remove(taskId);
        LocalDateTime now = LocalDateTime.now();
        jdbcTemplate.update(
                "UPDATE dial_task SET status = ?, pause_reason = '', updated_at = ? WHERE id = ?",
                status, now, taskId
        );
        t.setStatus(status);
        t.setPauseReason("");
        t.setUpdatedAt(now);
        auditLogService.record(user.username(), "running".equals(status) ? "DIAL_TASK_START" : "DIAL_TASK_PAUSE",
                "dial_task", String.valueOf(taskId), ("running".equals(status) ? "启动" : "暂停") + "外呼任务 " + t.getName());

        if ("running".equals(status)) {
            // Dispatched outside DB transaction so runtime callbacks immediately see committed CallRecord rows
            dispatchTaskWave(t);
            t = taskMapper.selectById(taskId);
        }
        return toTaskView(t, loadScriptNames(user.tenantId()), loadLineNames(user.tenantId()), loadUserNames(user.tenantId()));
    }

    @Transactional
    public void deleteTask(AuthUser user, Long taskId) {
        DialTask t = requireTaskWritable(user, taskId);
        if ("running".equals(t.getStatus())) {
            throw new BizException(422, "运行中的任务请先暂停后再删除");
        }
        if (liveCallService.countActiveCallsForTask(taskId) > 0) {
            throw new BizException(422, "当前任务仍有进行中的通话，请等待通话结束后再删除");
        }
        leadMapper.delete(new LambdaQueryWrapper<DialLead>().eq(DialLead::getTaskId, taskId));
        taskMapper.deleteById(taskId);
        auditLogService.record(user.username(), "DIAL_TASK_DELETE", "dial_task", String.valueOf(taskId), "删除外呼任务 " + t.getName());
    }

    /**
     * Quick single outbound call directly from「正在呼叫」.
     * The chosen line decides the path: a sim line is answered inside voice-runtime, while chitu_ws / sip_rtp lines
     * go through the same real telephony binding as task dialing (see {@link #bindRealTelephonyLeg}).
     */
    public Map<String, Object> startQuickCall(AuthUser user, Map<String, Object> body) {
        requireTenantActive(user.tenantId());
        String rawPhone = str(body.get("phone"), "");
        String phone = PHONE_CLEAN_RE.matcher(rawPhone).replaceAll("");
        if (phone.length() < 5 || phone.length() > 20) throw new BizException(422, "请输入有效电话号码");
        if (loadActiveBlacklistSet(user.tenantId()).contains(phone)) {
            throw new BizException(422, "该号码命中通话黑名单，禁止发起外呼");
        }
        if (externalBlacklistService.findBlacklisted(List.of(phone)).containsKey(phone)) {
            throw new BizException(422, "该号码命中从库黑名单，禁止发起外呼");
        }
        if (liveCallService.countActiveCallsForUser(user) >= 20) {
            throw new BizException(429, "当前活跃通话路数已达上限，请先挂断部分会话");
        }

        SipLine line = null;
        Long lineId = toLong(body.get("lineId"));
        if (lineId != null && lineId > 0) {
            line = lineMapper.selectById(lineId);
            if (line == null || !Objects.equals(line.getTenantId(), user.tenantId())) {
                throw new BizException(422, "所选外呼线路不存在");
            }
            if (line.getEnabled() == null || line.getEnabled() == 0) {
                throw new BizException(422, "所选外呼线路已停用，请先在线路管理中启用");
            }
        }
        String dialMode = LiveCallService.normalizeDialMode(line == null ? null : line.getDialMode());
        boolean realMedia = !"sim".equals(dialMode);

        Long scriptId = toLong(body.get("scriptId"));
        BotScript script = scriptId != null
                ? scriptMapper.selectById(scriptId)
                : scriptMapper.selectOne(new LambdaQueryWrapper<BotScript>()
                        .eq(BotScript::getTenantId, user.tenantId())
                        .orderByDesc(BotScript::getEnabled)
                        .orderByAsc(BotScript::getId)
                        .last("LIMIT 1"));
        if (script == null || !Objects.equals(script.getTenantId(), user.tenantId())) {
            throw new BizException(422, "请先配置可用话术");
        }

        String customerName = str(body.get("customerName"), "外呼客户");
        if (customerName.length() > 64) customerName = customerName.substring(0, 64);
        String company = str(body.get("companyName"), "即时外呼");
        if (company.length() > 128) company = company.substring(0, 128);
        DialLead tempLead = new DialLead();
        tempLead.setPhone(phone);
        tempLead.setCustomerName(customerName);
        tempLead.setVarsJson(toJson(Map.of("company", company, "name", customerName)));

        DialTask tempTask = new DialTask();
        tempTask.setName("即时外呼");
        tempTask.setScriptId(script.getId());
        tempTask.setLineId(line != null ? line.getId() : null);

        String callUuid = "call-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        LiveCallService.LiveCallState st;
        // Capacity check and registration are one step: task dispatch counts the same lines under this lock
        dispatchLock.lock();
        try {
            int tenantMaxConcurrency = tenantService.getMaxConcurrency(user.tenantId());
            if (liveCallService.countActiveCallsTotal(user.tenantId()) >= tenantMaxConcurrency) {
                throw new BizException(429, "当前企业租户并发已满（" + tenantMaxConcurrency + " 路），请稍后再试");
            }
            if (realMedia && liveCallService.countActiveCallsForLine(line.getId()) >= lineConcurrencyLimit(line)) {
                throw new BizException(429, "所选外呼线路并发已满，请稍后再试或更换线路");
            }
            st = liveCallService.registerDialingCall(
                    user.tenantId(), user.id(), tempTask, tempLead, script.getName(), callUuid, "outbound", dialMode, ""
            );
        } finally {
            dispatchLock.unlock();
        }

        Map<String, Object> compiledScripts = botScriptService.buildAllCompiledScriptsForRuntime(user.tenantId());
        Object compiledGraph = compiledScripts.get(String.valueOf(script.getId()));
        Map<String, Object> runtimeRes = runtimeClient.startLiveCallSafe(buildRuntimeStartRequest(
                callUuid, user.tenantId(), null, script, compiledGraph != null ? compiledGraph : Map.of(),
                phone, customerName, Boolean.TRUE.equals(body.get("autoCustomer")),
                Map.of("name", customerName, "company", company), dialMode, line
        ));
        if (!Boolean.TRUE.equals(runtimeRes.get("accepted"))) {
            // The runtime states the real cause: SIP line unregistered, line already in a call, INVITE refused ...
            String detail = str(runtimeRes.get("detail"), "").trim();
            if (detail.isEmpty() || "语音执行面暂未连接".equals(detail)) {
                detail = "语音执行面暂未连接，无法发起实时呼叫";
            }
            liveCallService.abortFailedDial(st, detail);
            auditLogService.record(user.username(), "QUICK_DIAL_FAILED", "call_record", callUuid,
                    "即时外呼失败（" + maskPhone(phone) + "）：" + detail);
            throw new BizException(502, detail);
        }

        RealLegResult leg;
        try {
            leg = bindRealTelephonyLeg(callUuid, st, phone, dialMode, line, runtimeRes);
        } catch (Exception e) {
            // The CTI bridge threw instead of answering: roll back exactly like a rejected dial
            log.warn("Quick dial {} real-leg binding threw: {}", callUuid, e.toString());
            leg = RealLegResult.fail("话路绑定异常（" + e.getClass().getSimpleName() + "）");
        }
        if (!leg.accepted()) {
            // The telephony leg never went out, so the provisioned runtime session must not keep ringing
            releaseRuntimeSessionQuietly(callUuid);
            String reason = ("sip_rtp".equals(dialMode) ? "SIP 外呼失败: " : "赤兔外呼失败: ") + leg.message();
            liveCallService.abortFailedDial(st, reason);
            auditLogService.record(user.username(), "QUICK_DIAL_FAILED", "call_record", callUuid,
                    "即时外呼失败（" + maskPhone(phone) + "）：" + reason);
            throw new BizException(502, reason);
        }
        if (realMedia) {
            auditLogService.record(user.username(), "QUICK_DIAL", "call_record", callUuid,
                    "即时实线外呼（" + line.getName() + " · " + dialMode + "）：" + maskPhone(phone));
        }
        return liveCallService.toCallView(st);
    }

    /** One SIP registration carries one call at a time, whatever the configured limit says. */
    private int lineConcurrencyLimit(SipLine line) {
        if ("sip_rtp".equals(LiveCallService.normalizeDialMode(line.getDialMode()))) return 1;
        return line.getConcurrencyLimit() == null ? 1 : Math.max(1, line.getConcurrencyLimit());
    }

    // ==================== Background Scheduler ====================

    @Scheduled(fixedDelay = 2000)
    public void scheduledDispatchTick() {
        List<DialTask> runningTasks = taskMapper.selectList(new LambdaQueryWrapper<DialTask>()
                .eq(DialTask::getStatus, "running")
                .orderByAsc(DialTask::getId));
        int count = runningTasks.size();
        if (count == 0) return;
        int offset = Math.floorMod(roundRobinCursor.getAndIncrement(), count);
        for (int i = 0; i < count; i++) {
            DialTask task = runningTasks.get((offset + i) % count);
            try {
                dispatchTaskWave(task);
            } catch (Exception e) {
                log.warn("Scheduler tick error for task {}: {}", task.getId(), e.getMessage());
            }
        }
    }

    private record PendingDialJob(
            DialTask task,
            DialLead lead,
            SipLine line,
            BotScript script,
            Object compiledGraph,
            String callUuid,
            String dialMode,
            LiveCallService.LiveCallState liveState
    ) {
        boolean realMedia() { return !"sim".equals(dialMode); }
    }

    private record RealLegResult(boolean accepted, String message) {
        static RealLegResult ok() { return new RealLegResult(true, ""); }
        static RealLegResult fail(String message) { return new RealLegResult(false, message); }
    }

    private void dispatchTaskWave(DialTask task) {
        List<PendingDialJob> jobs = new ArrayList<>();
        if (!dispatchLock.tryLock()) {
            return;
        }
        try {
            // Re-verify task is still running inside lock
            DialTask fresh = taskMapper.selectById(task.getId());
            if (fresh == null || !"running".equals(fresh.getStatus())) return;

            // Enforce tenant active/expiry status on scheduled dispatch: auto-pause tasks if suspended or expired
            SysTenant tenant = tenantService.findByIdCached(fresh.getTenantId());
            if (!tenantService.isTenantActive(tenant)) {
                jdbcTemplate.update(
                        "UPDATE dial_task SET status = 'paused', pause_reason = '企业租户已停用或服务已到期', updated_at = ? WHERE id = ? AND status = 'running'",
                        LocalDateTime.now(), fresh.getId()
                );
                log.warn("Auto-paused task {} because tenant {} is suspended or expired", fresh.getId(), fresh.getTenantId());
                return;
            }

            if (!isWithinScheduleWindow(fresh.getScheduleJson(), LocalTime.now())) {
                return;
            }

            int activeForTask = liveCallService.countActiveCallsForTask(fresh.getId());
            int activeForTenant = liveCallService.countActiveCallsTotal(fresh.getTenantId());
            int tenantCap = Math.max(0, tenantService.getMaxConcurrency(fresh.getTenantId()) - activeForTenant);
            if (tenantCap <= 0) return;

            int taskCap = fresh.getConcurrency() == null ? 1 : Math.max(1, fresh.getConcurrency());
            int lineCap = taskCap;
            SipLine line = fresh.getLineId() != null ? lineMapper.selectById(fresh.getLineId()) : null;
            if (line != null) {
                if (line.getEnabled() == null || line.getEnabled() == 0) return;
                if (liveCallService.isLineInCooldown(line.getId())) return;
                int activeForLine = liveCallService.countActiveCallsForLine(line.getId());
                lineCap = Math.max(0, lineConcurrencyLimit(line) - activeForLine);
            }

            int slots = Math.min(Math.min(Math.max(0, taskCap - activeForTask), lineCap), tenantCap);
            if (slots <= 0) return;

            int intervalSec = loadUserDialInterval(fresh.getOwnerUserId());
            if (liveCallService.isWithinDialInterval(fresh.getOwnerUserId(), intervalSec)) {
                return;
            }

            LocalDateTime now = LocalDateTime.now();
            List<DialLead> pending = leadMapper.selectList(new LambdaQueryWrapper<DialLead>()
                    .eq(DialLead::getTenantId, fresh.getTenantId())
                    .eq(DialLead::getTaskId, fresh.getId())
                    .eq(DialLead::getStatus, "pending")
                    .and(w -> w.isNull(DialLead::getNextRetryAt).or().le(DialLead::getNextRetryAt, now))
                    .orderByAsc(DialLead::getId)
                    .last("LIMIT " + slots));

            if (pending.isEmpty()) {
                if (activeForTask == 0) {
                    long totalPendingIncludingScheduled = leadMapper.selectCount(new LambdaQueryWrapper<DialLead>()
                            .eq(DialLead::getTenantId, fresh.getTenantId())
                            .eq(DialLead::getTaskId, fresh.getId())
                            .in(DialLead::getStatus, List.of("pending", "calling")));
                    if (totalPendingIncludingScheduled == 0) {
                        jdbcTemplate.update(
                                "UPDATE dial_task SET status = 'paused', pause_reason = '', updated_at = ? WHERE id = ? AND status = 'running'",
                                now, fresh.getId()
                        );
                    }
                }
                return;
            }

            Set<String> blacklist = loadActiveBlacklistSet(fresh.getTenantId());
            Map<String, ExternalBlacklistService.ExternalBlacklistHit> externalHits =
                    externalBlacklistService.findBlacklisted(pending.stream().map(DialLead::getPhone).toList());
            BotScript script = scriptMapper.selectById(fresh.getScriptId());
            if (script == null) return;
            Map<String, Object> compiledScripts = botScriptService.buildAllCompiledScriptsForRuntime(fresh.getTenantId());
            Object compiledGraph = compiledScripts.get(String.valueOf(script.getId()));
            if (compiledGraph == null) return;

            String lineDialMode = LiveCallService.normalizeDialMode(line == null ? null : line.getDialMode());
            for (DialLead lead : pending) {
                if (blacklist.contains(lead.getPhone()) || externalHits.containsKey(lead.getPhone())) {
                    LocalDateTime blockedAt = LocalDateTime.now();
                    int updated = jdbcTemplate.update(
                            "UPDATE dial_lead SET status = 'blocked_blacklist', updated_at = ? WHERE id = ? AND status = 'pending'",
                            blockedAt, lead.getId()
                    );
                    if (updated > 0) {
                        jdbcTemplate.update(
                                "UPDATE dial_task SET done_count = done_count + 1, updated_at = ? WHERE id = ?",
                                blockedAt, fresh.getId()
                        );
                    }
                    continue;
                }

                String callUuid = "call-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
                int claimed = jdbcTemplate.update(
                        "UPDATE dial_lead SET status = 'calling', last_call_uuid = ?, updated_at = ? WHERE id = ? AND status = 'pending'",
                        callUuid, LocalDateTime.now(), lead.getId()
                );
                if (claimed == 0) continue;

                try {
                    LiveCallService.LiveCallState st = liveCallService.registerDialingCall(
                            fresh.getTenantId(), fresh.getOwnerUserId(), fresh, lead, script.getName(), callUuid,
                            "outbound", lineDialMode, ""
                    );
                    jobs.add(new PendingDialJob(fresh, lead, line, script, compiledGraph, callUuid, lineDialMode, st));
                } catch (Exception regEx) {
                    log.warn("Failed to register dialing state for lead {}: {}", lead.getId(), regEx.getMessage());
                    jdbcTemplate.update(
                            "UPDATE dial_lead SET status = 'pending', updated_at = ? WHERE id = ? AND status = 'calling'",
                            LocalDateTime.now(), lead.getId()
                    );
                }
            }
        } finally {
            // Release dispatchLock BEFORE network I/O (voice-runtime & Chitu CTI HTTP)
            dispatchLock.unlock();
        }

        for (PendingDialJob job : jobs) {
            try {
                dialDispatchExecutor.execute(() -> executeDialJobAsync(job));
            } catch (RejectedExecutionException rejected) {
                log.warn("Dial dispatch pool saturated, requeuing lead {} for task {}", job.lead().getId(), job.task().getId());
                requeueLeadWithoutPause(job, "外呼派发队列繁忙，稍后自动重试", false, 3);
            }
        }
    }

    private void executeDialJobAsync(PendingDialJob job) {
        try {
            Map<String, Object> vars = parseLeadVars(job.lead().getVarsJson(), job.lead().getCustomerName());
            Map<String, Object> req = buildRuntimeStartRequest(
                    job.callUuid(), job.task().getTenantId(), job.task().getId(), job.script(), job.compiledGraph(),
                    job.lead().getPhone(), job.lead().getCustomerName(), !job.realMedia(), vars, job.dialMode(), job.line()
            );

            // Step 1: Pre-provision Python runtime session (and for sip_rtp, send real SIP INVITE)
            Map<String, Object> res = runtimeClient.startLiveCallSafe(req);
            if (!Boolean.TRUE.equals(res.get("accepted"))) {
                String reason = str(res.get("detail"), "执行面离线");
                handleDialJobFailure(job, reason, false);
                return;
            }

            // Step 2: Bind the real telephony leg to the provisioned session
            RealLegResult leg;
            try {
                leg = bindRealTelephonyLeg(
                        job.callUuid(), job.liveState(), job.lead().getPhone(), job.dialMode(), job.line(), res
                );
            } catch (Exception e) {
                log.warn("Task {} real-leg binding threw for {}: {}", job.task().getId(), job.callUuid(), e.toString());
                leg = RealLegResult.fail("话路绑定异常（" + e.getClass().getSimpleName() + "）");
            }
            if (!leg.accepted()) {
                String reason = ("sip_rtp".equals(job.dialMode()) ? "SIP 外呼失败: " : "赤兔外呼失败: ") + leg.message();
                handleDialJobFailure(job, reason, true);
                auditLogService.record("scheduler", "CHITU_DIAL_FAILED", "dial_task",
                        String.valueOf(job.task().getId()),
                        reason + "（" + maskPhone(job.lead().getPhone()) + "）");
                return;
            }
            consecutiveInfraFailures.remove(job.task().getId());
        } catch (Exception e) {
            log.warn("Unexpected error executing dial job {} for task {}: {}", job.callUuid(), job.task().getId(), e.toString());
            handleDialJobFailure(job, "外呼派发异常: " + e.getClass().getSimpleName(), true);
        }
    }

    private enum FailureCategory {
        TRANSIENT_BUSY,
        INFRA_FAILURE,
        LEAD_FAILURE
    }

    private FailureCategory classifyDialFailure(String reason) {
        String lower = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        if (lower.contains("正在通话中") || lower.contains("503")
                || lower.contains("并发") || lower.contains("线路忙")) {
            return FailureCategory.TRANSIENT_BUSY;
        }
        if (lower.contains("暂未连接") || lower.contains("离线") || lower.contains("尚未注册")
                || lower.contains("未就绪") || lower.contains("connection refused")
                || lower.contains("timeout") || lower.contains("timed out")
                || lower.contains("i/o error") || lower.contains("执行面")) {
            return FailureCategory.INFRA_FAILURE;
        }
        return FailureCategory.LEAD_FAILURE;
    }

    private void handleDialJobFailure(PendingDialJob job, String reason, boolean cleanupRuntime) {
        FailureCategory category = classifyDialFailure(reason);
        if (category == FailureCategory.TRANSIENT_BUSY) {
            requeueLeadWithoutPause(job, reason, cleanupRuntime, LiveCallService.DEFAULT_UNANSWERED_COOLDOWN_SEC);
            log.info("Task {} line busy for {}, requeued with cooldown: {}", job.task().getId(), maskPhone(job.lead().getPhone()), reason);
            return;
        }
        if (category == FailureCategory.INFRA_FAILURE) {
            int failures = consecutiveInfraFailures
                    .computeIfAbsent(job.task().getId(), k -> new AtomicInteger(0))
                    .incrementAndGet();
            boolean immediatePause = reason != null && (reason.contains("暂未连接") || reason.contains("离线") || reason.contains("尚未注册"));
            if (immediatePause || failures >= INFRA_FAILURE_PAUSE_THRESHOLD) {
                rollbackFailedDialJob(job, reason, cleanupRuntime);
                log.warn("Paused task {} after {} infra failure(s) ({}): {}", job.task().getId(), failures, maskPhone(job.lead().getPhone()), reason);
            } else {
                requeueLeadWithoutPause(job, reason, cleanupRuntime, LiveCallService.DEFAULT_UNANSWERED_COOLDOWN_SEC);
                log.warn("Task {} infra failure {}/{} for {}, will retry: {}", job.task().getId(), failures, INFRA_FAILURE_PAUSE_THRESHOLD, maskPhone(job.lead().getPhone()), reason);
            }
            return;
        }
        // Single-lead business failure (e.g. invalid number, 404, 603 rejected): NEVER pause the entire task
        consecutiveInfraFailures.remove(job.task().getId());
        if (cleanupRuntime) {
            releaseRuntimeSessionQuietly(job.callUuid());
        }
        liveCallService.abortFailedDial(job.liveState(), reason);
        completeOrRetryFailedLead(job, reason);
        log.info("Task {} skipped single failed lead {} without pausing task: {}", job.task().getId(), maskPhone(job.lead().getPhone()), reason);
    }

    private void requeueLeadWithoutPause(PendingDialJob job, String reason, boolean cleanupRuntime, int cooldownSec) {
        if (cleanupRuntime) {
            releaseRuntimeSessionQuietly(job.callUuid());
        }
        LocalDateTime now = LocalDateTime.now();
        liveCallService.abortFailedDial(job.liveState(), reason);
        if (job.line() != null && job.realMedia()) {
            liveCallService.markLineCooldown(job.line().getId(), cooldownSec);
        }
        jdbcTemplate.update(
                "UPDATE dial_lead SET status = 'pending', updated_at = ? WHERE id = ? AND status = 'calling'",
                now, job.lead().getId()
        );
    }

    private void completeOrRetryFailedLead(PendingDialJob job, String reason) {
        LocalDateTime now = LocalDateTime.now();
        String lower = reason == null ? "" : reason.toLowerCase(Locale.ROOT);
        boolean unretryable = lower.contains("空号") || lower.contains("号码为空") || lower.contains("非法")
                || lower.contains("404") || lower.contains("unallocated");
        int[] retryCfg = parseRetryConfig(job.task().getRetryJson());
        int currentRetry = job.lead().getRetryCount() == null ? 0 : job.lead().getRetryCount();
        if (!unretryable && retryCfg[0] > 0 && currentRetry < retryCfg[0]) {
            jdbcTemplate.update(
                    "UPDATE dial_lead SET status = 'pending', retry_count = ?, next_retry_at = ?, updated_at = ? "
                            + "WHERE id = ? AND status = 'calling'",
                    currentRetry + 1, now.plusMinutes(retryCfg[1]), now, job.lead().getId()
            );
            return;
        }
        int updated = jdbcTemplate.update(
                "UPDATE dial_lead SET status = 'done', next_retry_at = NULL, updated_at = ? WHERE id = ? AND status = 'calling'",
                now, job.lead().getId()
        );
        if (updated > 0) {
            jdbcTemplate.update(
                    "UPDATE dial_task SET done_count = done_count + 1, updated_at = ? WHERE id = ?",
                    now, job.task().getId()
            );
        }
    }

    /**
     * Body of POST /internal/v1/calls/start shared by task dialing and quick dial, so both entry points hand
     * voice-runtime the same view of the call (dial mode, real-media flag, line credentials, auto-customer policy).
     */
    private Map<String, Object> buildRuntimeStartRequest(
            String callUuid,
            Long tenantId,
            Long taskId,
            BotScript script,
            Object compiledGraph,
            String phone,
            String customerName,
            boolean autoCustomer,
            Map<String, Object> variables,
            String dialMode,
            SipLine line
    ) {
        boolean realMedia = !"sim".equals(dialMode);
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("callUuid", callUuid);
        req.put("externalCallId", "");
        req.put("dialMode", dialMode);
        req.put("realMedia", realMedia);
        req.put("tenantId", tenantId);
        if (taskId != null) req.put("taskId", taskId);
        req.put("scriptId", script.getId());
        req.put("compiledGraph", compiledGraph);
        req.put("phone", phone);
        req.put("customerName", customerName);
        // A real line can only be answered by the callee, so the scripted auto-customer must never run on it
        req.put("autoCustomer", !realMedia && autoCustomer);
        req.put("variables", variables);
        if (line != null) {
            req.put("line", infraSyncService.toRuntimeLine(line));
        }
        return req;
    }

    /**
     * Step 2 of an outbound dial: attach the telephony leg to the runtime session provisioned in Step 1.
     * sip_rtp sessions already carry the call-id of the SIP INVITE sent by the runtime; chitu_ws sessions need the
     * Chitu CTI dial API (OpenAPI or native dedicated_ai) to place the call; sim sessions have nothing to bind.
     */
    private RealLegResult bindRealTelephonyLeg(
            String callUuid,
            LiveCallService.LiveCallState st,
            String phone,
            String dialMode,
            SipLine line,
            Map<String, Object> startRes
    ) {
        if ("sip_rtp".equals(dialMode)) {
            String sipCid = str(startRes.get("externalCallId"), "");
            if (!sipCid.isEmpty()) {
                liveCallService.bindExternalCallId(st, "sip_rtp", sipCid);
            }
            return RealLegResult.ok();
        }
        if (!"chitu_ws".equals(dialMode)) {
            return RealLegResult.ok();
        }
        String[] extSeat = resolveCtiExtAndSeat(line);
        String customDialPath = str(infraSyncService.parseLineExtra(line.getExtraJson()).get("ctiDialPath"), "");
        ChituCtiClient.DialResult dialRes = chituCtiClient.dialOutbound(
                extSeat[0], extSeat[1], phone, callUuid, customDialPath
        );
        if (!dialRes.accepted()) {
            return RealLegResult.fail(dialRes.message());
        }
        String extId = dialRes.externalCallId();
        liveCallService.bindExternalCallId(st, "chitu_ws", extId);
        if (extId != null && !extId.isBlank() && !extId.equals(callUuid)) {
            runtimeClient.bindCallAliasSafe(callUuid, extId);
        }
        return RealLegResult.ok();
    }

    /** Chitu extension + CTI seat for a line: wsExt (or username) plus ctiSeatNumber, falling back to the owner's seat. */
    private String[] resolveCtiExtAndSeat(SipLine line) {
        Map<String, Object> extra = infraSyncService.parseLineExtra(line.getExtraJson());
        String ext = (line.getWsExt() != null && !line.getWsExt().isBlank())
                ? line.getWsExt().trim()
                : (line.getUsername() == null ? "" : line.getUsername().trim());
        String seat = str(extra.get("ctiSeatNumber"), "");
        if (seat.isEmpty() && line.getOwnerUserId() != null) {
            SysUser owner = userMapper.selectById(line.getOwnerUserId());
            if (owner != null && owner.getSeatNumber() != null && !owner.getSeatNumber().isBlank()) {
                seat = owner.getSeatNumber().trim();
            }
        }
        if (seat.isEmpty()) seat = ext;
        return new String[]{ext, seat};
    }

    private void releaseRuntimeSessionQuietly(String callUuid) {
        try {
            runtimeClient.controlLiveCall(callUuid, Map.of("action", "hangup"));
        } catch (Exception ignored) {
        }
    }

    private void rollbackFailedDialJob(PendingDialJob job, String reason, boolean cleanupRuntime) {
        if (cleanupRuntime) {
            releaseRuntimeSessionQuietly(job.callUuid());
        }
        LocalDateTime now = LocalDateTime.now();
        liveCallService.abortFailedDial(job.liveState(), reason);
        jdbcTemplate.update(
                "UPDATE dial_lead SET status = 'pending', updated_at = ? WHERE id = ? AND status = 'calling'",
                now, job.lead().getId()
        );
        String safePauseReason = reason == null ? "外呼失败已暂停" : (reason.length() > 240 ? reason.substring(0, 240) : reason);
        jdbcTemplate.update(
                "UPDATE dial_task SET status = 'paused', pause_reason = ?, updated_at = ? WHERE id = ? AND status = 'running'",
                safePauseReason, now, job.task().getId()
        );
    }

    private String maskPhone(String phone) {
        if (phone == null || phone.length() < 7) return "***";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    // ==================== Helpers ====================

    private DialTask requireTaskWritable(AuthUser user, Long taskId) {
        DialTask t = taskMapper.selectById(taskId);
        if (t == null || !Objects.equals(t.getTenantId(), user.tenantId())) {
            throw new BizException(404, "外呼任务不存在");
        }
        if (!user.isAdmin() && !Objects.equals(t.getOwnerUserId(), user.id())) {
            throw new BizException(403, "无权操作他人外呼任务");
        }
        return t;
    }

    private void recalcTaskTotal(Long taskId) {
        long total = leadMapper.selectCount(new LambdaQueryWrapper<DialLead>().eq(DialLead::getTaskId, taskId));
        long done = leadMapper.selectCount(new LambdaQueryWrapper<DialLead>()
                .eq(DialLead::getTaskId, taskId)
                .in(DialLead::getStatus, List.of("done", "blocked_blacklist")));
        jdbcTemplate.update(
                "UPDATE dial_task SET total_count = ?, done_count = ?, updated_at = ? WHERE id = ?",
                (int) total, (int) done, LocalDateTime.now(), taskId
        );
    }

    private Map<String, Object> parseLeadVars(String varsJson, String customerName) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (varsJson != null && !varsJson.isBlank()) {
            try {
                Map<?, ?> parsed = objectMapper.readValue(varsJson, Map.class);
                parsed.forEach((k, v) -> {
                    if (k != null && v != null) out.put(String.valueOf(k), v);
                });
            } catch (Exception ignored) {
            }
        }
        out.putIfAbsent("name", customerName == null ? "" : customerName);
        return out;
    }

    private int loadUserDialInterval(Long ownerUserId) {
        if (ownerUserId == null) return 0;
        UserPushConfig cfg = pushConfigMapper.selectOne(new LambdaQueryWrapper<UserPushConfig>()
                .eq(UserPushConfig::getUserId, ownerUserId)
                .eq(UserPushConfig::getSection, "more"));
        if (cfg == null || cfg.getPayloadJson() == null) return 0;
        try {
            Map<?, ?> m = objectMapper.readValue(cfg.getPayloadJson(), Map.class);
            return Math.max(0, toInt(m.get("dialIntervalSec"), 0));
        } catch (Exception e) {
            return 0;
        }
    }

    private Set<String> loadActiveBlacklistSet(Long tenantId) {
        LocalDateTime now = LocalDateTime.now();
        Set<String> set = new HashSet<>();
        for (CallBlacklist b : blacklistMapper.selectList(new LambdaQueryWrapper<CallBlacklist>()
                .eq(CallBlacklist::getTenantId, tenantId))) {
            if (b.getExpireAt() == null || b.getExpireAt().isAfter(now)) {
                set.add(b.getPhone());
            }
        }
        return set;
    }

    private Map<Long, String> loadTaskNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        taskMapper.selectList(new LambdaQueryWrapper<DialTask>().eq(DialTask::getTenantId, tenantId))
                .forEach(t -> m.put(t.getId(), t.getName()));
        return m;
    }

    private Map<Long, String> loadScriptNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().eq(BotScript::getTenantId, tenantId))
                .forEach(s -> m.put(s.getId(), s.getName()));
        return m;
    }

    private Map<Long, String> loadLineNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        lineMapper.selectList(new LambdaQueryWrapper<SipLine>().eq(SipLine::getTenantId, tenantId))
                .forEach(l -> m.put(l.getId(), l.getName()));
        return m;
    }

    private Map<Long, String> loadUserNames(Long tenantId) {
        Map<Long, String> m = new HashMap<>();
        userMapper.selectList(new LambdaQueryWrapper<SysUser>().eq(SysUser::getTenantId, tenantId))
                .forEach(u -> m.put(u.getId(), (u.getDisplayName() != null && !u.getDisplayName().isBlank()) ? u.getDisplayName() : u.getUsername()));
        return m;
    }

    private SipLine resolveDefaultRealLineForOwner(Long tenantId, Long ownerUserId) {
        if (tenantId == null || ownerUserId == null) return null;
        List<SipLine> owned = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getTenantId, tenantId)
                .eq(SipLine::getOwnerUserId, ownerUserId)
                .eq(SipLine::getEnabled, 1)
                .orderByAsc(SipLine::getId));
        SipLine chituFallback = null;
        for (SipLine l : owned) {
            String mode = LiveCallService.normalizeDialMode(l.getDialMode());
            if ("sip_rtp".equals(mode)) return l;
            if ("chitu_ws".equals(mode) && chituFallback == null) chituFallback = l;
        }
        return chituFallback;
    }

    private boolean extractLineRegistered(Map<String, Object> statusMap, Long lineId) {
        if (statusMap == null || lineId == null) return false;
        Object raw = statusMap.get(String.valueOf(lineId));
        if (raw instanceof Map<?, ?> m) {
            return Boolean.TRUE.equals(m.get("registered"));
        }
        return false;
    }

    public boolean isWithinScheduleWindow(String scheduleJson, LocalTime now) {
        String[] range = parseScheduleRange(scheduleJson);
        try {
            LocalTime start = LocalTime.parse(range[0]);
            LocalTime end = LocalTime.parse(range[1]);
            if (start.equals(end)) return true;
            if (start.isBefore(end)) {
                return !now.isBefore(start) && !now.isAfter(end);
            }
            // Overnight window (e.g. 22:00 - 06:00)
            return !now.isBefore(start) || !now.isAfter(end);
        } catch (Exception ignored) {
            return true;
        }
    }

    private String[] parseScheduleRange(String scheduleJson) {
        String start = "08:30";
        String end = "21:00";
        if (scheduleJson != null && !scheduleJson.isBlank()) {
            try {
                Map<?, ?> m = objectMapper.readValue(scheduleJson, Map.class);
                start = normalizeHm(str(m.get("start"), start), start);
                end = normalizeHm(str(m.get("end"), end), end);
            } catch (Exception ignored) {
            }
        }
        return new String[]{start, end};
    }

    private int[] parseRetryConfig(String retryJson) {
        int maxRetry = 0;
        int intervalMin = 30;
        if (retryJson != null && !retryJson.isBlank()) {
            try {
                Map<?, ?> m = objectMapper.readValue(retryJson, Map.class);
                maxRetry = Math.max(0, Math.min(5, toInt(m.get("maxRetry"), 0)));
                intervalMin = Math.max(1, Math.min(1440, toInt(m.get("intervalMin"), 30)));
            } catch (Exception ignored) {
            }
        }
        return new int[]{maxRetry, intervalMin};
    }

    private String normalizeHm(String raw, String fallback) {
        if (raw == null) return fallback;
        String s = raw.trim();
        if (!s.matches("^\\d{2}:\\d{2}$")) return fallback;
        try {
            LocalTime.parse(s);
            return s;
        } catch (Exception e) {
            return fallback;
        }
    }

    private Map<String, Object> toTaskView(DialTask t, Map<Long, String> scriptNames, Map<Long, String> lineNames, Map<Long, String> userNames) {
        String[] sched = parseScheduleRange(t.getScheduleJson());
        int[] retry = parseRetryConfig(t.getRetryJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("code", "TSK-" + (1000 + t.getId()));
        m.put("name", t.getName());
        m.put("ownerUserId", t.getOwnerUserId());
        m.put("ownerName", t.getOwnerUserId() == null ? "" : userNames.getOrDefault(t.getOwnerUserId(), "坐席#" + t.getOwnerUserId()));
        m.put("scriptId", t.getScriptId());
        m.put("script", scriptNames.getOrDefault(t.getScriptId(), "话术#" + t.getScriptId()));
        m.put("lineId", t.getLineId());
        m.put("line", t.getLineId() == null ? "自动分配线路" : lineNames.getOrDefault(t.getLineId(), "线路#" + t.getLineId()));
        m.put("status", t.getStatus());
        m.put("pauseReason", t.getPauseReason() == null ? "" : t.getPauseReason());
        m.put("scheduleStart", sched[0]);
        m.put("scheduleEnd", sched[1]);
        m.put("maxRetry", retry[0]);
        m.put("retryIntervalMin", retry[1]);
        m.put("concurrency", t.getConcurrency());
        m.put("activeCalls", liveCallService.countActiveCallsForTask(t.getId()));
        m.put("total", t.getTotalCount() == null ? 0 : t.getTotalCount());
        m.put("done", t.getDoneCount() == null ? 0 : t.getDoneCount());
        m.put("connected", t.getConnectedCount() == null ? 0 : t.getConnectedCount());
        m.put("intentAB", t.getIntentAbCount() == null ? 0 : t.getIntentAbCount());
        m.put("updatedAt", t.getUpdatedAt() != null ? t.getUpdatedAt().format(FMT) : "");
        return m;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(v).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private int toInt(Object v, int def) {
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return def;
        }
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }
}
