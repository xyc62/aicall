package com.aicall.module.bot.service;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.mapper.VoiceProfileMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.bot.entity.*;
import com.aicall.module.bot.mapper.*;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class BotScriptService {
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final int MAX_WORKSPACE_JSON_CHARS = 2 * 1024 * 1024;
    private static final int MAX_KB_ITEMS = 500;
    /** Base64 length of the largest script audio the voice runtime accepts: 8MiB (8,388,608 bytes) encodes to 11,184,812 characters. */
    private static final int MAX_SCRIPT_AUDIO_BASE64_LEN = 11_200_000;
    private static final java.util.regex.Pattern SAFE_AUDIO_KEY_RE = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final BotGroupMapper groupMapper;
    private final BotScriptMapper scriptMapper;
    private final BotScriptRevisionMapper revisionMapper;
    private final BotKnowledgeMapper knowledgeMapper;
    private final BotSemanticLabelMapper labelMapper;
    private final BotTrainHistoryMapper trainHistoryMapper;
    private final VoiceProfileMapper voiceProfileMapper;
    private final ScriptGraphCompiler compiler;
    private final VoiceRuntimeClient runtimeClient;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final JdbcTemplate jdbcTemplate;

    public BotScriptService(
            BotGroupMapper groupMapper,
            BotScriptMapper scriptMapper,
            BotScriptRevisionMapper revisionMapper,
            BotKnowledgeMapper knowledgeMapper,
            BotSemanticLabelMapper labelMapper,
            BotTrainHistoryMapper trainHistoryMapper,
            VoiceProfileMapper voiceProfileMapper,
            ScriptGraphCompiler compiler,
            VoiceRuntimeClient runtimeClient,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            JdbcTemplate jdbcTemplate
    ) {
        this.groupMapper = groupMapper;
        this.scriptMapper = scriptMapper;
        this.revisionMapper = revisionMapper;
        this.knowledgeMapper = knowledgeMapper;
        this.labelMapper = labelMapper;
        this.trainHistoryMapper = trainHistoryMapper;
        this.voiceProfileMapper = voiceProfileMapper;
        this.compiler = compiler;
        this.runtimeClient = runtimeClient;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.jdbcTemplate = jdbcTemplate;
    }

    // ==================== Groups ====================

    public List<Map<String, Object>> listGroups(AuthUser user) {
        return groupMapper.selectList(new LambdaQueryWrapper<BotGroup>()
                        .eq(BotGroup::getTenantId, user.tenantId())
                        .orderByAsc(BotGroup::getSortOrder)
                        .orderByAsc(BotGroup::getId))
                .stream()
                .map(g -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", g.getId());
                    m.put("name", g.getName());
                    return m;
                }).toList();
    }

    @Transactional
    public Map<String, Object> createGroup(AuthUser user, String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.isEmpty() || clean.length() > 64) {
            throw new BizException(422, "分组名称不能为空且不超过 64 字符");
        }
        BotGroup g = new BotGroup();
        g.setTenantId(user.tenantId());
        g.setName(clean);
        g.setSortOrder((int) (groupMapper.selectCount(new LambdaQueryWrapper<BotGroup>()
                .eq(BotGroup::getTenantId, user.tenantId())) + 1));
        g.setCreatedAt(LocalDateTime.now());
        groupMapper.insert(g);
        auditLogService.record(user.username(), "BOT_GROUP_CREATE", "bot_group", String.valueOf(g.getId()), "新建话术分组 " + clean);
        return Map.of("id", g.getId(), "name", g.getName());
    }

    @Transactional
    public void deleteGroup(AuthUser user, Long groupId) {
        BotGroup g = groupMapper.selectById(groupId);
        if (g == null || !Objects.equals(g.getTenantId(), user.tenantId())) {
            throw new BizException(404, "分组不存在");
        }
        groupMapper.deleteById(groupId);
        List<BotScript> scripts = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, user.tenantId())
                .eq(BotScript::getGroupId, groupId));
        for (BotScript s : scripts) {
            s.setGroupId(0L);
            scriptMapper.updateById(s);
        }
        auditLogService.record(user.username(), "BOT_GROUP_DELETE", "bot_group", String.valueOf(groupId), "删除话术分组 " + g.getName());
    }

    // ==================== Scripts ====================

    public List<Map<String, Object>> listScripts(AuthUser user) {
        List<BotScript> rows = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, user.tenantId())
                .orderByDesc(BotScript::getEnabled)
                .orderByDesc(BotScript::getUpdatedAt)
                .orderByDesc(BotScript::getId));
        Map<Long, Integer> sizeMap = loadScriptSizesBatch(user.tenantId());
        return rows.stream().map(s -> toScriptDto(s, sizeMap.getOrDefault(s.getId(), 1024))).toList();
    }

    @Transactional
    public Map<String, Object> createScript(AuthUser user, Map<String, Object> body) {
        String name = str(body.get("name"), "");
        if (name.isEmpty() || name.length() > 128) {
            throw new BizException(422, "话术名称不能为空且不超过 128 字符");
        }
        String category = str(body.get("category"), "pro");
        if (!Set.of("pro", "normal", "llm").contains(category)) category = "pro";
        Long groupId = validateGroupOwnership(user.tenantId(), toLong(body.get("groupId"), 0L));

        BotScript s = new BotScript();
        s.setTenantId(user.tenantId());
        s.setGroupId(groupId);
        s.setOwnerUserId(user.id());
        s.setName(name);
        s.setCategory(category);
        // 新建话术须先经管理员审核
        s.setStatus(user.isAdmin() ? "draft" : "pending_review");
        s.setEnabled(0);
        s.setIndustry(truncateStr(str(body.get("industry"), "企业服务"), 64));
        s.setSubIndustry(truncateStr(str(body.get("subIndustry"), "广告推广"), 64));
        s.setDescription(truncateStr(str(body.get("desc"), "新建自定义外呼话术流程。"), 512));
        s.setNeedsReload(1);
        s.setCreatedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.insert(s);

        BotScriptRevision rev = new BotScriptRevision();
        rev.setScriptId(s.getId());
        rev.setVersionNo(1);
        rev.setFlowsJson(toJson(defaultFlows(s.getId())));
        rev.setSettingsJson(toJson(defaultSettings()));
        rev.setAfterCallJson(toJson(defaultAfterCallRules()));
        rev.setCompiledHash("");
        rev.setCreatedBy(user.username());
        rev.setCreatedAt(LocalDateTime.now());
        revisionMapper.insert(rev);

        auditLogService.record(user.username(), "BOT_SCRIPT_CREATE", "bot_script", String.valueOf(s.getId()), "新建话术 " + name);
        return toScriptDto(s, rev.getFlowsJson().length() + rev.getSettingsJson().length());
    }

    public Map<String, Object> getWorkspace(AuthUser user, Long scriptId) {
        BotScript s = requireScriptReadable(user, scriptId);
        BotScriptRevision rev = ensureLatestRevision(s, user.username());
        List<BotKnowledge> kbs = knowledgeMapper.selectList(new LambdaQueryWrapper<BotKnowledge>()
                .eq(BotKnowledge::getTenantId, user.tenantId())
                .eq(BotKnowledge::getScriptId, scriptId)
                .orderByAsc(BotKnowledge::getId));

        Map<String, Object> flowsMap = readMap(rev.getFlowsJson());
        if (!flowsMap.containsKey("10")) flowsMap.put("10", List.of());
        if (!flowsMap.containsKey("20")) flowsMap.put("20", List.of());

        List<Map<String, Object>> kbDtos = new ArrayList<>();
        Map<String, Integer> grpCounts = new LinkedHashMap<>();
        grpCounts.put("业务核心问题", 0);
        grpCounts.put("价格与优惠", 0);
        grpCounts.put("拒绝与异议", 0);
        Map<String, Integer> grpIds = new LinkedHashMap<>();
        int nextGid = 1;
        for (String gn : grpCounts.keySet()) grpIds.put(gn, nextGid++);

        for (BotKnowledge kb : kbs) {
            String gn = kb.getGroupName() == null || kb.getGroupName().isBlank() ? "业务核心问题" : kb.getGroupName();
            grpCounts.put(gn, grpCounts.getOrDefault(gn, 0) + 1);
            if (!grpIds.containsKey(gn)) grpIds.put(gn, nextGid++);
            kbDtos.add(toKbDto(kb, grpIds.get(gn)));
        }

        List<Map<String, Object>> kbGroupDtos = new ArrayList<>();
        for (Map.Entry<String, Integer> e : grpIds.entrySet()) {
            Map<String, Object> gm = new LinkedHashMap<>();
            gm.put("id", e.getValue());
            gm.put("name", e.getKey());
            gm.put("count", grpCounts.getOrDefault(e.getKey(), 0));
            kbGroupDtos.add(gm);
        }

        int bytes = (rev.getFlowsJson() == null ? 0 : rev.getFlowsJson().length())
                + (rev.getSettingsJson() == null ? 0 : rev.getSettingsJson().length());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("script", toScriptDto(s, bytes));
        out.put("revision", Map.of(
                "id", rev.getId(),
                "versionNo", rev.getVersionNo(),
                "compiledHash", rev.getCompiledHash() == null ? "" : rev.getCompiledHash(),
                "createdAt", rev.getCreatedAt() != null ? rev.getCreatedAt().format(FMT) : ""
        ));
        out.put("flows", flowsMap);
        out.put("kbGroups", kbGroupDtos);
        out.put("kbItems", kbDtos);
        out.put("afterCallRules", readList(rev.getAfterCallJson()));
        out.put("settings", readMap(rev.getSettingsJson()));
        out.put("trainHistory", listTrainHistory(user, scriptId));
        return out;
    }

    @Transactional
    public Map<String, Object> saveWorkspace(AuthUser user, Long scriptId, Map<String, Object> body) {
        BotScript s = requireScriptWritable(user, scriptId);
        // Serialize concurrent workspace writes per script via row lock
        jdbcTemplate.queryForObject("SELECT id FROM bot_script WHERE id = ? FOR UPDATE", Long.class, scriptId);
        BotScriptRevision rev = ensureLatestRevision(s, user.username());

        // Optimistic lock: if client sends expectedVersionNo, reject stale overwrites with 409
        if (body.containsKey("expectedVersionNo") && body.get("expectedVersionNo") != null) {
            int expectedVer = toInt(body.get("expectedVersionNo"), -1);
            int currentVer = rev.getVersionNo() == null ? 1 : rev.getVersionNo();
            if (expectedVer > 0 && expectedVer != currentVer) {
                throw new BizException(409, "话术已被其他窗口或成员修改（当前版本 v" + currentVer + "），请刷新后再保存");
            }
        }

        if (body.containsKey("flows") && body.get("flows") != null) {
            String json = toJson(body.get("flows"));
            if (json.length() > MAX_WORKSPACE_JSON_CHARS) {
                throw new BizException(422, "流程配置体积超过上限 (2MB)");
            }
            rev.setFlowsJson(json);
        }
        if (body.containsKey("settings") && body.get("settings") != null) {
            String json = toJson(body.get("settings"));
            if (json.length() > MAX_WORKSPACE_JSON_CHARS) {
                throw new BizException(422, "话术设置体积超过上限");
            }
            rev.setSettingsJson(json);
        }
        if (body.containsKey("afterCallRules") && body.get("afterCallRules") != null) {
            String json = toJson(body.get("afterCallRules"));
            if (json.length() > MAX_WORKSPACE_JSON_CHARS) {
                throw new BizException(422, "话后规则体积超过上限");
            }
            rev.setAfterCallJson(json);
        }
        rev.setVersionNo((rev.getVersionNo() == null ? 1 : rev.getVersionNo()) + 1);
        revisionMapper.updateById(rev);

        if (body.containsKey("kbItems") && body.get("kbItems") instanceof List<?> rawKbs) {
            if (rawKbs.size() > MAX_KB_ITEMS) {
                throw new BizException(422, "单个话术知识库条数不能超过 " + MAX_KB_ITEMS);
            }
            Map<Integer, String> groupNameById = new HashMap<>();
            if (body.get("kbGroups") instanceof List<?> rawGrps) {
                for (Object obj : rawGrps) {
                    if (obj instanceof Map<?, ?> m) {
                        groupNameById.put(toInt(m.get("id"), 1), truncateStr(str(m.get("name"), "业务核心问题"), 64));
                    }
                }
            }
            // Preserve existing bot_knowledge IDs in place so script audio keys (kb_{id}) NEVER orphan on workspace save!
            List<BotKnowledge> existingKbs = knowledgeMapper.selectList(new LambdaQueryWrapper<BotKnowledge>()
                    .eq(BotKnowledge::getTenantId, user.tenantId())
                    .eq(BotKnowledge::getScriptId, scriptId));
            Set<Long> staleIds = new LinkedHashSet<>();
            for (BotKnowledge ek : existingKbs) {
                if (ek.getId() != null) staleIds.add(ek.getId());
            }
            Set<Long> seenIds = new HashSet<>();
            for (Object obj : rawKbs) {
                if (!(obj instanceof Map<?, ?> m)) continue;
                BotKnowledge kb = fromKbMap(user.tenantId(), scriptId, m, groupNameById);
                Long incomingId = toLong(m.get("id"), null);
                if (incomingId != null && staleIds.contains(incomingId) && seenIds.add(incomingId)) {
                    kb.setId(incomingId);
                    knowledgeMapper.updateById(kb);
                    staleIds.remove(incomingId);
                } else {
                    kb.setId(null);
                    knowledgeMapper.insert(kb);
                }
            }
            if (!staleIds.isEmpty()) {
                knowledgeMapper.delete(new LambdaQueryWrapper<BotKnowledge>()
                        .eq(BotKnowledge::getTenantId, user.tenantId())
                        .eq(BotKnowledge::getScriptId, scriptId)
                        .in(BotKnowledge::getId, staleIds));
            }
        }

        if (body.get("meta") instanceof Map<?, ?> meta) {
            String newName = str(meta.get("name"), "");
            if (!newName.isEmpty()) {
                if (newName.length() > 128) throw new BizException(422, "话术名称不能超过 128 字符");
                s.setName(newName);
            }
            if (meta.containsKey("desc")) s.setDescription(truncateStr(str(meta.get("desc"), s.getDescription()), 512));
            if (meta.containsKey("industry")) s.setIndustry(truncateStr(str(meta.get("industry"), s.getIndustry()), 64));
            if (meta.containsKey("subIndustry")) s.setSubIndustry(truncateStr(str(meta.get("subIndustry"), s.getSubIndustry()), 64));
            if (meta.containsKey("groupId")) {
                s.setGroupId(validateGroupOwnership(user.tenantId(), toLong(meta.get("groupId"), s.getGroupId())));
            }
        }

        s.setNeedsReload(1);
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.updateById(s);

        return getWorkspace(user, scriptId);
    }

    @Transactional
    public Map<String, Object> enableScript(AuthUser user, Long scriptId) {
        BotScript target = requireScriptReadable(user, scriptId);
        List<BotScript> all = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, user.tenantId()));
        for (BotScript s : all) {
            int val = Objects.equals(s.getId(), scriptId) ? 1 : 0;
            if (!Objects.equals(s.getEnabled(), val)) {
                s.setEnabled(val);
                scriptMapper.updateById(s);
            }
        }
        target.setEnabled(1);
        auditLogService.record(user.username(), "BOT_SCRIPT_ENABLE", "bot_script", String.valueOf(scriptId), "启用话术 " + target.getName());
        return toScriptDto(target, 1024);
    }

    /**
     * P1-9 Fix: Keep network call to voice-runtime outside DB transaction, and only clear needsReload when runtime actually loaded!
     */
    public Map<String, Object> compileAndReload(AuthUser user, Long scriptId, boolean publish) {
        BotScript s = requireScriptWritable(user, scriptId);
        // 未过审话术仅管理员可编译重载/发布
        if (!user.isAdmin() && ("pending_review".equals(s.getStatus()) || "rejected".equals(s.getStatus()))) {
            throw new BizException(403, "话术尚未通过管理员审核，无法重载或发布");
        }
        BotScriptRevision latest = ensureLatestRevision(s, user.username());
        List<BotKnowledge> kbs = knowledgeMapper.selectList(new LambdaQueryWrapper<BotKnowledge>()
                .eq(BotKnowledge::getTenantId, user.tenantId())
                .eq(BotKnowledge::getScriptId, scriptId));
        List<BotSemanticLabel> labels = labelMapper.selectList(new LambdaQueryWrapper<BotSemanticLabel>()
                .eq(BotSemanticLabel::getTenantId, user.tenantId()));

        ScriptGraphCompiler.CompileResult compiled = compiler.compile(s, latest, kbs, labels);
        if (!compiled.ok()) {
            throw new BizException(422, "话术图编译失败：" + String.join("；", compiled.errors()));
        }

        // Push to voice-runtime outside transaction
        Map<String, Object> runtimeSync = runtimeClient.loadCompiledScriptSafe(compiled.graph());
        boolean runtimeLoaded = Boolean.TRUE.equals(runtimeSync.get("loaded"));

        latest.setCompiledHash(compiled.compiledHash());
        revisionMapper.updateById(latest);

        s.setPublishedRevId(latest.getId());
        s.setNeedsReload(runtimeLoaded ? 0 : 1);
        if (publish) {
            s.setStatus("online");
        }
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.updateById(s);

        auditLogService.record(user.username(), publish ? "BOT_SCRIPT_PUBLISH" : "BOT_SCRIPT_RELOAD",
                "bot_script", String.valueOf(scriptId),
                (publish ? "发布并重载话术 " : "编译重载话术 ") + s.getName()
                        + " (hash=" + compiled.compiledHash().substring(0, 8) + ", synced=" + runtimeLoaded + ")");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("script", toScriptDto(s, (latest.getFlowsJson() == null ? 0 : latest.getFlowsJson().length())
                + (latest.getSettingsJson() == null ? 0 : latest.getSettingsJson().length())));
        out.put("compiledHash", compiled.compiledHash());
        out.put("warnings", compiled.warnings());
        out.put("nodeCount", ((Map<?, ?>) compiled.graph().get("nodes")).size());
        out.put("kbCount", ((List<?>) compiled.graph().get("knowledge")).size());
        out.put("runtimeSynced", runtimeLoaded);
        out.put("runtimeSync", runtimeSync);
        return out;
    }

    /** 管理员审核：通过后话术回到 draft，可继续编辑与发布 */
    public Map<String, Object> approveScript(AuthUser user, Long scriptId) {
        BotScript s = requireScriptWritable(user, scriptId);
        if (!"pending_review".equals(s.getStatus()) && !"rejected".equals(s.getStatus())) {
            throw new BizException(422, "该话术不在待审核状态");
        }
        s.setStatus("draft");
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.updateById(s);
        auditLogService.record(user.username(), "BOT_SCRIPT_APPROVE", "bot_script", String.valueOf(scriptId),
                "审核通过话术 " + s.getName());
        return Map.of("id", scriptId, "status", s.getStatus());
    }

    /** 管理员审核：驳回后创建者可修改后重新提交 */
    public Map<String, Object> rejectScript(AuthUser user, Long scriptId, String reason) {
        BotScript s = requireScriptWritable(user, scriptId);
        if (!"pending_review".equals(s.getStatus())) {
            throw new BizException(422, "该话术不在待审核状态");
        }
        s.setStatus("rejected");
        s.setEnabled(0);
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.updateById(s);
        auditLogService.record(user.username(), "BOT_SCRIPT_REJECT", "bot_script", String.valueOf(scriptId),
                "驳回话术 " + s.getName() + (reason == null || reason.isBlank() ? "" : "：" + reason));
        return Map.of("id", scriptId, "status", s.getStatus());
    }

    /** 创建者重新提交审核 */
    public Map<String, Object> submitScriptForReview(AuthUser user, Long scriptId) {
        BotScript s = requireScriptWritable(user, scriptId);
        if (!"rejected".equals(s.getStatus()) && !"draft".equals(s.getStatus())) {
            throw new BizException(422, "仅草稿或已驳回的话术可提交审核");
        }
        s.setStatus("pending_review");
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.updateById(s);
        auditLogService.record(user.username(), "BOT_SCRIPT_SUBMIT_REVIEW", "bot_script", String.valueOf(scriptId),
                "提交话术审核 " + s.getName());
        return Map.of("id", scriptId, "status", s.getStatus());
    }

    @Transactional
    public void deleteScript(AuthUser user, Long scriptId) {
        BotScript s = requireScriptWritable(user, scriptId);
        if (s.getEnabled() != null && s.getEnabled() == 1) {
            throw new BizException(422, "启用中的话术禁止直接删除，请先切换启用其他话术");
        }
        revisionMapper.delete(new LambdaQueryWrapper<BotScriptRevision>().eq(BotScriptRevision::getScriptId, scriptId));
        knowledgeMapper.delete(new LambdaQueryWrapper<BotKnowledge>().eq(BotKnowledge::getScriptId, scriptId));
        trainHistoryMapper.delete(new LambdaQueryWrapper<BotTrainHistory>().eq(BotTrainHistory::getScriptId, scriptId));
        scriptMapper.deleteById(scriptId);
        runtimeClient.evictScriptSafe(scriptId);
        auditLogService.record(user.username(), "BOT_SCRIPT_DELETE", "bot_script", String.valueOf(scriptId), "删除话术 " + s.getName());
    }

    public Map<String, Object> exportScript(AuthUser user, Long scriptId) {
        Map<String, Object> ws = getWorkspace(user, scriptId);
        @SuppressWarnings("unchecked")
        Map<String, Object> scriptDto = (Map<String, Object>) ws.get("script");

        Map<String, Object> scriptMeta = new LinkedHashMap<>();
        scriptMeta.put("name", str(scriptDto.get("name"), "未命名话术"));
        scriptMeta.put("category", str(scriptDto.get("category"), "pro"));
        scriptMeta.put("industry", str(scriptDto.get("industry"), "企业服务"));
        scriptMeta.put("subIndustry", str(scriptDto.get("subIndustry"), "广告推广"));
        scriptMeta.put("desc", str(scriptDto.get("desc"), ""));

        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("format", "aicall-script-package");
        pkg.put("schemaVersion", 1);
        pkg.put("exportedAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        pkg.put("script", scriptMeta);
        pkg.put("flows", ws.get("flows"));
        pkg.put("kbGroups", ws.get("kbGroups"));
        pkg.put("kbItems", ws.get("kbItems"));
        pkg.put("afterCallRules", ws.get("afterCallRules"));
        pkg.put("settings", ws.get("settings"));

        auditLogService.record(user.username(), "BOT_SCRIPT_EXPORT", "bot_script", String.valueOf(scriptId),
                "导出话术包 " + scriptMeta.get("name"));
        return pkg;
    }

    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> importScript(AuthUser user, Map<String, Object> body) {
        if (body == null || body.isEmpty()) {
            throw new BizException(422, "话术导入数据不能为空");
        }
        Map<String, Object> pkg = body.get("packageData") instanceof Map<?, ?> rawPkg
                ? (Map<String, Object>) rawPkg
                : body;

        Map<String, Object> scriptMeta = pkg.get("script") instanceof Map<?, ?> rawMeta
                ? (Map<String, Object>) rawMeta
                : Map.of();

        String name = str(body.get("name"), "");
        if (name.isEmpty()) name = str(scriptMeta.get("name"), "");
        if (name.isEmpty()) name = "导入话术";
        name = truncateStr(name, 128);

        String category = str(body.get("category"), "");
        if (category.isEmpty()) category = str(scriptMeta.get("category"), "pro");
        if (!Set.of("pro", "normal", "llm").contains(category)) category = "pro";

        Long groupId = validateGroupOwnership(user.tenantId(), toLong(body.get("groupId"), 0L));
        String industry = truncateStr(str(scriptMeta.get("industry"), "企业服务"), 64);
        String subIndustry = truncateStr(str(scriptMeta.get("subIndustry"), "广告推广"), 64);
        String desc = truncateStr(str(scriptMeta.get("desc"), "通过话术包导入创建。"), 512);

        if (!(pkg.get("flows") instanceof Map<?, ?>) && !(pkg.get("kbItems") instanceof List<?>)) {
            throw new BizException(422, "话术包格式无效：缺少 flows 或 kbItems 数据");
        }

        BotScript s = new BotScript();
        s.setTenantId(user.tenantId());
        s.setGroupId(groupId);
        s.setOwnerUserId(user.id());
        s.setName(name);
        s.setCategory(category);
        // 导入话术同样须先经管理员审核
        s.setStatus(user.isAdmin() ? "draft" : "pending_review");
        s.setEnabled(0);
        s.setIndustry(industry);
        s.setSubIndustry(subIndustry);
        s.setDescription(desc);
        s.setNeedsReload(1);
        s.setCreatedAt(LocalDateTime.now());
        s.setUpdatedAt(LocalDateTime.now());
        scriptMapper.insert(s);

        Map<String, Object> normalizedFlows = new LinkedHashMap<>();
        int flowCount = 0;
        int nodeCount = 0;
        if (pkg.get("flows") instanceof Map<?, ?> rawFlows) {
            for (String flowKey : List.of("10", "20")) {
                Object rawList = rawFlows.get(flowKey);
                List<Map<String, Object>> cleanedList = new ArrayList<>();
                if (rawList instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> fm) {
                            Map<String, Object> copy = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> entry : fm.entrySet()) {
                                copy.put(String.valueOf(entry.getKey()), entry.getValue());
                            }
                            copy.put("scriptId", s.getId());
                            if (copy.get("nodes") instanceof List<?> nl) {
                                nodeCount += nl.size();
                            }
                            cleanedList.add(copy);
                            flowCount++;
                        }
                    }
                }
                normalizedFlows.put(flowKey, cleanedList);
            }
        }
        if (flowCount == 0) {
            normalizedFlows = defaultFlows(s.getId());
            flowCount = 1;
            nodeCount = 2;
        }

        String flowsJson = toJson(normalizedFlows);
        if (flowsJson.length() > MAX_WORKSPACE_JSON_CHARS) {
            throw new BizException(422, "导入流程配置体积超过上限 (2MB)");
        }

        Map<String, Object> mergedSettings = new LinkedHashMap<>(defaultSettings());
        if (pkg.get("settings") instanceof Map<?, ?> rawSettings) {
            for (Map.Entry<?, ?> entry : rawSettings.entrySet()) {
                mergedSettings.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        String settingsJson = toJson(mergedSettings);
        if (settingsJson.length() > MAX_WORKSPACE_JSON_CHARS) {
            throw new BizException(422, "导入话术设置体积超过上限");
        }

        List<?> afterCallList = pkg.get("afterCallRules") instanceof List<?> rawRules
                ? rawRules
                : defaultAfterCallRules();
        String afterCallJson = toJson(afterCallList);
        if (afterCallJson.length() > MAX_WORKSPACE_JSON_CHARS) {
            throw new BizException(422, "导入话后规则体积超过上限");
        }

        BotScriptRevision rev = new BotScriptRevision();
        rev.setScriptId(s.getId());
        rev.setVersionNo(1);
        rev.setFlowsJson(flowsJson);
        rev.setSettingsJson(settingsJson);
        rev.setAfterCallJson(afterCallJson);
        rev.setCompiledHash("");
        rev.setCreatedBy(user.username());
        rev.setCreatedAt(LocalDateTime.now());
        revisionMapper.insert(rev);

        int kbCount = 0;
        if (pkg.get("kbItems") instanceof List<?> rawKbs) {
            if (rawKbs.size() > MAX_KB_ITEMS) {
                throw new BizException(422, "导入知识库条数不能超过 " + MAX_KB_ITEMS);
            }
            Map<Integer, String> groupNameById = new HashMap<>();
            if (pkg.get("kbGroups") instanceof List<?> rawGrps) {
                for (Object obj : rawGrps) {
                    if (obj instanceof Map<?, ?> m) {
                        groupNameById.put(toInt(m.get("id"), 1), truncateStr(str(m.get("name"), "业务核心问题"), 64));
                    }
                }
            }
            for (Object obj : rawKbs) {
                if (!(obj instanceof Map<?, ?> m)) continue;
                BotKnowledge kb = fromKbMap(user.tenantId(), s.getId(), m, groupNameById);
                kb.setId(null);
                knowledgeMapper.insert(kb);
                kbCount++;
            }
        }

        auditLogService.record(user.username(), "BOT_SCRIPT_IMPORT", "bot_script", String.valueOf(s.getId()),
                "导入话术包 " + name + "（流程=" + flowCount + "，节点=" + nodeCount + "，知识库=" + kbCount + "）");

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("script", toScriptDto(s, flowsJson.length() + settingsJson.length()));
        out.put("importedFlowCount", flowCount);
        out.put("importedNodeCount", nodeCount);
        out.put("importedKbCount", kbCount);
        return out;
    }

    // ==================== Semantic Labels ====================

    public List<Map<String, Object>> listSemanticLabels(AuthUser user) {
        return labelMapper.selectList(new LambdaQueryWrapper<BotSemanticLabel>()
                        .eq(BotSemanticLabel::getTenantId, user.tenantId())
                        .orderByDesc(BotSemanticLabel::getId))
                .stream()
                .map(this::toLabelDto)
                .toList();
    }

    @Transactional
    public Map<String, Object> createSemanticLabel(AuthUser user, String name, String keys) {
        String cleanName = name == null ? "" : name.trim();
        String cleanKeys = keys == null ? "" : keys.trim();
        if (cleanName.isEmpty() || cleanName.length() > 64) {
            throw new BizException(422, "标签名称不能为空且不超过 64 字符");
        }
        if (cleanKeys.isEmpty() || cleanKeys.length() > 1000) {
            throw new BizException(422, "关键字集合不能为空且不超过 1000 字符");
        }
        BotSemanticLabel lbl = new BotSemanticLabel();
        lbl.setTenantId(user.tenantId());
        lbl.setName(cleanName);
        lbl.setKeysText(cleanKeys);
        lbl.setHits(0);
        lbl.setUpdatedAt(LocalDateTime.now());
        labelMapper.insert(lbl);
        auditLogService.record(user.username(), "SEMANTIC_LABEL_CREATE", "semantic_label", String.valueOf(lbl.getId()), "新增语义标签 " + cleanName);
        return toLabelDto(lbl);
    }

    @Transactional
    public void deleteSemanticLabel(AuthUser user, Long id) {
        BotSemanticLabel lbl = labelMapper.selectById(id);
        if (lbl == null || !Objects.equals(lbl.getTenantId(), user.tenantId())) {
            throw new BizException(404, "语义标签不存在");
        }
        labelMapper.deleteById(id);
        auditLogService.record(user.username(), "SEMANTIC_LABEL_DELETE", "semantic_label", String.valueOf(id), "删除语义标签 " + lbl.getName());
    }

    // ==================== Simulation & Anti-Jump Batch Testing ====================

    /**
     * P0-3 Fix: Draft simulation NEVER overwrites voice-runtime's production compiled_scripts cache,
     * and binds session strictly to (tenantId, scriptId).
     */
    public Map<String, Object> startSimulation(AuthUser user, Long scriptId, Map<String, Object> body) {
        ScriptGraphCompiler.CompileResult compiled = compileCurrentScript(user, scriptId);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("tenantId", user.tenantId());
        req.put("scriptId", scriptId);
        req.put("compiledGraph", compiled.graph());
        req.put("variables", body != null && body.get("variables") instanceof Map<?, ?> ? body.get("variables") : Map.of());
        req.put("mode", body != null ? str(body.get("mode"), "text") : "text");
        return runtimeClient.simStart(req);
    }

    public Map<String, Object> stepSimulation(AuthUser user, Long scriptId, Map<String, Object> body) {
        requireScriptReadable(user, scriptId);
        if (body == null || str(body.get("sessionId"), "").isEmpty()) {
            throw new BizException(422, "缺少 sessionId");
        }
        Map<String, Object> req = new LinkedHashMap<>(body);
        req.put("tenantId", user.tenantId());
        req.put("scriptId", scriptId);
        return runtimeClient.simTurn(req);
    }

    @Transactional
    public Map<String, Object> runAntiJumpBatch(AuthUser user, Long scriptId, Map<String, Object> body) {
        ScriptGraphCompiler.CompileResult compiled = compileCurrentScript(user, scriptId);

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("tenantId", user.tenantId());
        req.put("scriptId", scriptId);
        req.put("compiledGraph", compiled.graph());
        Map<String, Object> report = runtimeClient.simBatch(req);

        BotTrainHistory row = new BotTrainHistory();
        row.setTenantId(user.tenantId());
        row.setScriptId(scriptId);
        row.setBatchCode("TR-" + (1000 + (System.currentTimeMillis() % 9000)));
        row.setTrainType("防乱跳回归仿真");
        int passed = toInt(report.get("passedCases"), 0);
        int total = toInt(report.get("totalCases"), 0);
        int totalRounds = toInt(report.get("totalRounds"), 0);
        row.setStatus(passed == total && total > 0 ? "全部通过" : "存在告警");
        row.setRounds(total > 0 ? Math.max(1, totalRounds / total) : 0);
        row.setConcurrency(1);
        row.setSessions(total);
        row.setTotalRounds(totalRounds);
        row.setPassedCases(passed);
        row.setTotalCases(total);
        row.setReportJson(toJson(report));
        row.setCreatedBy(user.username());
        row.setCreatedAt(LocalDateTime.now());
        trainHistoryMapper.insert(row);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("record", toTrainHistoryDto(row));
        out.put("report", report);
        return out;
    }

    public List<Map<String, Object>> listTrainHistory(AuthUser user, Long scriptId) {
        requireScriptReadable(user, scriptId);
        return trainHistoryMapper.selectList(new LambdaQueryWrapper<BotTrainHistory>()
                        .eq(BotTrainHistory::getTenantId, user.tenantId())
                        .eq(BotTrainHistory::getScriptId, scriptId)
                        .orderByDesc(BotTrainHistory::getId)
                        .last("LIMIT 30"))
                .stream()
                .map(this::toTrainHistoryDto)
                .toList();
    }

    // ==================== Script Utterance Audio (Record / TTS / Clone / Delete) ====================

    public List<Map<String, Object>> listAvailableCloneVoices(AuthUser user) {
        List<VoiceProfile> rows = voiceProfileMapper.selectList(new LambdaQueryWrapper<VoiceProfile>()
                .eq(VoiceProfile::getTenantId, user.tenantId())
                .eq(VoiceProfile::getStatus, "approved")
                .orderByDesc(VoiceProfile::getUpdatedAt));
        return rows.stream().map(v -> {
            String resolvedCode = resolveCloneVoiceCode(v);
            String title = (v.getDisplayName() != null && !v.getDisplayName().isBlank())
                    ? v.getDisplayName().trim() : v.getUsername();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", v.getId());
            m.put("username", v.getUsername());
            m.put("displayName", title);
            m.put("versionNo", v.getVersionNo());
            m.put("providerEngine", v.getProviderEngine());
            m.put("providerStatus", v.getProviderStatus());
            m.put("speechSeconds", v.getSpeechSeconds());
            m.put("hasRefAudio", v.getRefAudioPath() != null && !v.getRefAudioPath().isBlank());
            m.put("voiceCode", resolvedCode);
            m.put("label", title + " v" + v.getVersionNo() + " (" + v.getProviderEngine() + ")");
            return m;
        }).toList();
    }

    private String resolveCloneVoiceCode(VoiceProfile v) {
        if (v.getProviderVoiceId() != null && !v.getProviderVoiceId().isBlank()) {
            return v.getProviderVoiceId().trim();
        }
        return "clone:" + v.getUsername() + ":v" + (v.getVersionNo() == null ? 1 : v.getVersionNo());
    }

    public Map<String, Object> listScriptAudio(AuthUser user, Long scriptId) {
        requireScriptReadable(user, scriptId);
        return runtimeClient.listScriptAudio(scriptId);
    }

    public VoiceRuntimeClient.AudioPayload fetchScriptAudio(AuthUser user, Long scriptId, String itemKey) {
        requireScriptReadable(user, scriptId);
        String safeKey = validateAudioKey(itemKey);
        return runtimeClient.fetchScriptAudio(scriptId, safeKey);
    }

    public Map<String, Object> synthesizeScriptAudio(AuthUser user, Long scriptId, String itemKey, Map<String, Object> body) {
        requireScriptWritable(user, scriptId);
        String safeKey = validateAudioKey(itemKey);
        String text = body == null ? "" : str(body.get("text"), "");
        if (text.isEmpty()) {
            throw new BizException(422, "话术文本为空，无法合成音频");
        }
        String voiceCode = body == null ? "" : str(body.get("voiceCode"), "");
        String mode = body == null ? "tts" : str(body.get("mode"), "tts");
        String vcLower = voiceCode.toLowerCase(Locale.ROOT);
        boolean looksLikeCloneCode = vcLower.startsWith("clone:") || vcLower.startsWith("cosyvoice-");
        boolean isClone = "clone".equalsIgnoreCase(mode) || looksLikeCloneCode;
        VoiceProfile matchedClone = null;
        if (isClone) {
            // Enforce tenant ownership & approved status for all cloned voices (blocks cross-tenant / unapproved bypass via mode=tts)
            Long voiceProfileId = null;
            if (body != null && body.get("voiceProfileId") != null) {
                Object rawId = body.get("voiceProfileId");
                if (rawId instanceof Number n) {
                    voiceProfileId = n.longValue();
                } else {
                    try {
                        String s = String.valueOf(rawId).trim();
                        if (!s.isEmpty()) voiceProfileId = Long.parseLong(s);
                    } catch (NumberFormatException ignored) {
                        // ignore invalid numeric string
                    }
                }
            }
            List<VoiceProfile> approved = voiceProfileMapper.selectList(new LambdaQueryWrapper<VoiceProfile>()
                    .eq(VoiceProfile::getTenantId, user.tenantId())
                    .eq(VoiceProfile::getStatus, "approved")
                    .orderByDesc(VoiceProfile::getVersionNo)
                    .orderByDesc(VoiceProfile::getId));
            // 1. Exact ID match first (never shadowed by older versions when multi-version profiles exist)
            if (voiceProfileId != null) {
                for (VoiceProfile vp : approved) {
                    if (Objects.equals(vp.getId(), voiceProfileId)) {
                        matchedClone = vp;
                        break;
                    }
                }
            }
            // 2. Fallback to voiceCode match (newest version first)
            if (matchedClone == null && !voiceCode.isEmpty()) {
                for (VoiceProfile vp : approved) {
                    int ver = vp.getVersionNo() == null ? 1 : vp.getVersionNo();
                    if (voiceCode.equals(resolveCloneVoiceCode(vp))
                            || voiceCode.equals("clone:" + vp.getUsername() + ":v" + ver)
                            || voiceCode.equals("clone:" + vp.getUsername())) {
                        matchedClone = vp;
                        break;
                    }
                }
            }
            if (matchedClone == null) {
                throw new BizException(403, "所选克隆音色不存在、未审核通过或无权使用");
            }
            voiceCode = resolveCloneVoiceCode(matchedClone);
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("text", text);
        req.put("voiceCode", voiceCode);
        req.put("mode", isClone ? "clone" : "tts");
        if (matchedClone != null) {
            req.put("voiceProfileId", matchedClone.getId());
            req.put("providerEngine", matchedClone.getProviderEngine());
        }
        Map<String, Object> res = runtimeClient.synthesizeScriptAudio(scriptId, safeKey, req);
        auditLogService.record(user.username(), "SCRIPT_AUDIO_SYNTH", "bot_script",
                scriptId + "/" + safeKey, (isClone ? "克隆合成 " : "TTS合成 ") + voiceCode);
        return res;
    }

    public Map<String, Object> uploadScriptAudio(AuthUser user, Long scriptId, String itemKey, Map<String, Object> body) {
        requireScriptWritable(user, scriptId);
        String safeKey = validateAudioKey(itemKey);
        String b64 = body == null ? "" : str(body.get("audioBase64"), "");
        if (b64.isEmpty()) {
            throw new BizException(422, "录音内容不能为空");
        }
        // 8MiB = 8,388,608 bytes encodes to 11,184,812 Base64 characters; the same figure is enforced by the
        // voice runtime, so a file the frontend's 8MB check lets through is never refused here
        if (b64.length() > MAX_SCRIPT_AUDIO_BASE64_LEN) {
            throw new BizException(422, "单条录音文件不能超过 8MB");
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("audioBase64", b64);
        req.put("fileName", body == null ? "record.wav" : str(body.get("fileName"), "record.wav"));
        req.put("mimeType", body == null ? "audio/wav" : str(body.get("mimeType"), "audio/wav"));
        req.put("durationMs", body == null ? 0 : toInt(body.get("durationMs"), 0));
        Map<String, Object> res = runtimeClient.uploadScriptAudio(scriptId, safeKey, req);
        auditLogService.record(user.username(), "SCRIPT_AUDIO_UPLOAD", "bot_script",
                scriptId + "/" + safeKey, "上传/录制话术音频");
        return res;
    }

    public Map<String, Object> deleteScriptAudio(AuthUser user, Long scriptId, String itemKey) {
        requireScriptWritable(user, scriptId);
        String safeKey = validateAudioKey(itemKey);
        Map<String, Object> res = runtimeClient.deleteScriptAudio(scriptId, safeKey);
        auditLogService.record(user.username(), "SCRIPT_AUDIO_DELETE", "bot_script",
                scriptId + "/" + safeKey, "删除话术音频");
        return res;
    }

    private String validateAudioKey(String itemKey) {
        String clean = itemKey == null ? "" : itemKey.trim();
        if (!SAFE_AUDIO_KEY_RE.matcher(clean).matches()) {
            throw new BizException(422, "非法的音频条目标识");
        }
        return clean;
    }

    public Map<String, Object> buildAllCompiledScriptsForRuntime(Long tenantId) {
        Map<String, Object> result = new LinkedHashMap<>();
        List<BotScript> scripts = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, tenantId)
                .orderByAsc(BotScript::getId));
        List<BotSemanticLabel> labels = labelMapper.selectList(new LambdaQueryWrapper<BotSemanticLabel>()
                .eq(BotSemanticLabel::getTenantId, tenantId));
        for (BotScript s : scripts) {
            BotScriptRevision rev = findLatestRevision(s.getId());
            if (rev == null) continue;
            List<BotKnowledge> kbs = knowledgeMapper.selectList(new LambdaQueryWrapper<BotKnowledge>()
                    .eq(BotKnowledge::getTenantId, tenantId)
                    .eq(BotKnowledge::getScriptId, s.getId()));
            ScriptGraphCompiler.CompileResult compiled = compiler.compile(s, rev, kbs, labels);
            if (compiled.ok()) {
                result.put(String.valueOf(s.getId()), compiled.graph());
            }
        }
        return result;
    }

    // ==================== Internal Helpers ====================

    private ScriptGraphCompiler.CompileResult compileCurrentScript(AuthUser user, Long scriptId) {
        BotScript s = requireScriptReadable(user, scriptId);
        BotScriptRevision rev = ensureLatestRevision(s, user.username());
        List<BotKnowledge> kbs = knowledgeMapper.selectList(new LambdaQueryWrapper<BotKnowledge>()
                .eq(BotKnowledge::getTenantId, user.tenantId())
                .eq(BotKnowledge::getScriptId, scriptId));
        List<BotSemanticLabel> labels = labelMapper.selectList(new LambdaQueryWrapper<BotSemanticLabel>()
                .eq(BotSemanticLabel::getTenantId, user.tenantId()));
        ScriptGraphCompiler.CompileResult compiled = compiler.compile(s, rev, kbs, labels);
        if (!compiled.ok()) {
            throw new BizException(422, "话术图编译失败：" + String.join("；", compiled.errors()));
        }
        return compiled;
    }

    private BotScript requireScriptReadable(AuthUser user, Long scriptId) {
        BotScript s = scriptMapper.selectById(scriptId);
        if (s == null || !Objects.equals(s.getTenantId(), user.tenantId())) {
            throw new BizException(404, "话术不存在");
        }
        return s;
    }

    private BotScript requireScriptWritable(AuthUser user, Long scriptId) {
        BotScript s = requireScriptReadable(user, scriptId);
        if (!user.isAdmin() && !Objects.equals(s.getOwnerUserId(), user.id())) {
            throw new BizException(403, "仅系统管理员或话术创建者可修改、重载或删除该话术");
        }
        return s;
    }

    private Long validateGroupOwnership(Long tenantId, Long groupId) {
        if (groupId == null || groupId <= 0) return 0L;
        BotGroup g = groupMapper.selectById(groupId);
        if (g == null || !Objects.equals(g.getTenantId(), tenantId)) {
            throw new BizException(422, "所选话术分组不存在或无权访问");
        }
        return groupId;
    }

    private Map<Long, Integer> loadScriptSizesBatch(Long tenantId) {
        Map<Long, Integer> out = new HashMap<>();
        try {
            jdbcTemplate.query(
                    "SELECT r.script_id, MAX(LENGTH(r.flows_json) + LENGTH(r.settings_json)) AS sz "
                            + "FROM bot_script_revision r INNER JOIN bot_script s ON r.script_id = s.id "
                            + "WHERE s.tenant_id = ? GROUP BY r.script_id",
                    rs -> {
                        out.put(rs.getLong("script_id"), rs.getInt("sz"));
                    },
                    tenantId
            );
        } catch (Exception ignored) {
        }
        return out;
    }

    private BotScriptRevision findLatestRevision(Long scriptId) {
        return revisionMapper.selectOne(new LambdaQueryWrapper<BotScriptRevision>()
                .eq(BotScriptRevision::getScriptId, scriptId)
                .orderByDesc(BotScriptRevision::getVersionNo)
                .orderByDesc(BotScriptRevision::getId)
                .last("LIMIT 1"));
    }

    private BotScriptRevision ensureLatestRevision(BotScript s, String username) {
        BotScriptRevision rev = findLatestRevision(s.getId());
        if (rev != null) return rev;
        rev = new BotScriptRevision();
        rev.setScriptId(s.getId());
        rev.setVersionNo(1);
        rev.setFlowsJson(toJson(defaultFlows(s.getId())));
        rev.setSettingsJson(toJson(defaultSettings()));
        rev.setAfterCallJson(toJson(defaultAfterCallRules()));
        rev.setCompiledHash("");
        rev.setCreatedBy(username);
        rev.setCreatedAt(LocalDateTime.now());
        revisionMapper.insert(rev);
        return rev;
    }

    private Map<String, Object> toScriptDto(BotScript s, int sizeBytes) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("name", s.getName());
        m.put("category", s.getCategory());
        m.put("categoryLabel", "llm".equals(s.getCategory()) ? "大模型" : "normal".equals(s.getCategory()) ? "普通版" : "专业版");
        m.put("status", s.getStatus());
        m.put("enabled", s.getEnabled() != null && s.getEnabled() == 1);
        m.put("groupId", s.getGroupId() == null ? 0L : s.getGroupId());
        m.put("industry", s.getIndustry());
        m.put("subIndustry", s.getSubIndustry());
        m.put("account", "当前企业账号");
        m.put("size", String.format(Locale.ROOT, "%.1f KB", Math.max(1.0, sizeBytes / 1024.0)));
        m.put("updatedAt", s.getUpdatedAt() != null ? s.getUpdatedAt().format(FMT) : "");
        m.put("desc", s.getDescription());
        m.put("needsReload", s.getNeedsReload() != null && s.getNeedsReload() == 1);
        return m;
    }

    private Map<String, Object> toKbDto(BotKnowledge kb, int groupId) {
        Map<String, Object> extra = readMap(kb.getExtraJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", kb.getId());
        m.put("groupId", groupId);
        m.put("groupName", kb.getGroupName());
        m.put("title", kb.getTitle());
        m.put("type", kb.getKbType());
        m.put("tag", kb.getTag());
        m.put("highPriority", kb.getHighPriority() != null && kb.getHighPriority() == 1);
        m.put("isRecord", toInt(extra.get("isRecord"), 1));
        m.put("multiTurn", toBool(extra.get("multiTurn")));
        m.put("keys", kb.getKeysText());
        m.put("ask", kb.getAskText() == null ? "" : kb.getAskText());
        m.put("answerType", kb.getAnswerType());
        m.put("multiFlowId", kb.getMultiFlowId());
        m.put("jumpType", kb.getJumpType());
        m.put("jumpTarget", kb.getJumpTarget());
        m.put("transferExt", str(extra.get("transferExt"), ""));
        m.put("transferGroup", str(extra.get("transferGroup"), ""));
        m.put("ignoreSilence", toBool(extra.get("ignoreSilence")));
        m.put("followMain", kb.getFollowMain() == null || kb.getFollowMain() == 1);
        m.put("setGrade", kb.getSetGrade() != null && kb.getSetGrade() == 1);
        m.put("grade", kb.getGrade());
        m.put("sendSms", toBool(extra.get("sendSms")));
        m.put("joinBlack", kb.getJoinBlack() != null && kb.getJoinBlack() == 1);
        m.put("continuousPlayNum", toInt(extra.get("continuousPlayNum"), 0));
        m.put("voices", readList(kb.getVoicesJson()));
        m.put("updatedAt", kb.getUpdatedAt() != null ? kb.getUpdatedAt().format(FMT) : "");
        return m;
    }

    private BotKnowledge fromKbMap(Long tenantId, Long scriptId, Map<?, ?> m, Map<Integer, String> groupNameById) {
        BotKnowledge kb = new BotKnowledge();
        kb.setTenantId(tenantId);
        kb.setScriptId(scriptId);
        String gName = str(m.get("groupName"), "");
        if (gName.isEmpty()) {
            gName = groupNameById.getOrDefault(toInt(m.get("groupId"), 1), "业务核心问题");
        }
        kb.setGroupName(truncateStr(gName, 64));
        kb.setTitle(truncateStr(str(m.get("title"), "未命名知识库"), 128));
        kb.setKbType(truncateStr(str(m.get("type"), "业务问题"), 16));
        kb.setTag(truncateStr(str(m.get("tag"), ""), 64));
        kb.setHighPriority(toBool(m.get("highPriority")) ? 1 : 0);
        kb.setKeysText(str(m.get("keys"), ""));
        kb.setAskText(str(m.get("ask"), ""));
        kb.setAnswerType("multi".equals(str(m.get("answerType"), "single")) ? "multi" : "single");
        kb.setMultiFlowId(toLong(m.get("multiFlowId"), null));
        kb.setJumpType(truncateStr(str(m.get("jumpType"), "wait"), 16));
        kb.setJumpTarget(truncateStr(str(m.get("jumpTarget"), ""), 128));
        kb.setFollowMain(m.containsKey("followMain") ? (toBool(m.get("followMain")) ? 1 : 0) : 1);
        kb.setSetGrade(toBool(m.get("setGrade")) ? 1 : 0);
        kb.setGrade(truncateStr(str(m.get("grade"), ""), 32));
        kb.setJoinBlack(toBool(m.get("joinBlack")) ? 1 : 0);
        kb.setVoicesJson(toJson(m.get("voices") != null ? m.get("voices") : List.of()));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("isRecord", toInt(m.get("isRecord"), 1));
        extra.put("multiTurn", toBool(m.get("multiTurn")));
        extra.put("transferExt", truncateStr(str(m.get("transferExt"), ""), 64));
        extra.put("transferGroup", truncateStr(str(m.get("transferGroup"), ""), 64));
        extra.put("ignoreSilence", toBool(m.get("ignoreSilence")));
        extra.put("sendSms", toBool(m.get("sendSms")));
        extra.put("continuousPlayNum", toInt(m.get("continuousPlayNum"), 0));
        kb.setExtraJson(toJson(extra));
        kb.setUpdatedAt(LocalDateTime.now());
        return kb;
    }

    private Map<String, Object> toLabelDto(BotSemanticLabel l) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("name", l.getName());
        m.put("keys", l.getKeysText());
        m.put("hits", l.getHits() == null ? 0 : l.getHits());
        m.put("updatedAt", l.getUpdatedAt() != null ? l.getUpdatedAt().format(FMT) : "");
        return m;
    }

    private Map<String, Object> toTrainHistoryDto(BotTrainHistory h) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", h.getBatchCode());
        m.put("time", h.getCreatedAt() != null ? h.getCreatedAt().format(FMT) : "");
        m.put("type", h.getTrainType());
        m.put("status", h.getStatus());
        m.put("rounds", h.getRounds());
        m.put("concurrency", h.getConcurrency());
        m.put("sessions", h.getSessions());
        m.put("totalRounds", h.getTotalRounds());
        m.put("passedCases", h.getPassedCases());
        m.put("totalCases", h.getTotalCases());
        m.put("report", readMap(h.getReportJson()));
        return m;
    }

    private Map<String, Object> defaultFlows(Long scriptId) {
        long base = (scriptId == null ? 1L : scriptId) * 1000L;
        Map<String, Object> endNode = new LinkedHashMap<>();
        endNode.put("id", base + 2);
        endNode.put("name", "礼貌结束");
        endNode.put("tag", "结束");
        endNode.put("nodeType", 301);
        endNode.put("x", 340);
        endNode.put("y", 260);
        endNode.put("aiword", "好的，感谢您的接听，祝您生活愉快，再见！");
        endNode.put("isRecord", 1);
        endNode.put("enabledLlm", false);
        endNode.put("jumpType", "hangup");
        endNode.put("jumpTargetFlowName", "挂断");
        endNode.put("isBreak", false);
        endNode.put("setGrade", false);
        endNode.put("grade", "D类(需筛选)");
        endNode.put("sendSms", false);
        endNode.put("smsTemplateId", 0);

        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", base + 1);
        root.put("name", "开场白");
        root.put("tag", "开场触达");
        root.put("nodeType", 101);
        root.put("x", 340);
        root.put("y", 36);
        root.put("aiword", "您好！这边是智能语音服务顾问，请问现在方便沟通一分钟吗？");
        root.put("extraWords", List.of());
        root.put("isRecord", 1);
        root.put("enabledLlm", false);
        root.put("allBranchSwitch", false);
        root.put("unknowPriority", "node");
        root.put("repeatEnable", true);
        root.put("repeatCount", 1);
        root.put("isBreak", true);
        root.put("breakMode", 3);
        root.put("breakPercent", 25);
        root.put("setGrade", false);
        root.put("grade", "C类(很少)");
        root.put("speedEnable", true);
        root.put("responseSpeed", 1004);
        root.put("sendSms", false);
        root.put("smsTemplateId", 0);
        root.put("branches", defaultBranches(base + 2));

        Map<String, Object> mainFlow = new LinkedHashMap<>();
        mainFlow.put("id", base + 10);
        mainFlow.put("name", "开场白");
        mainFlow.put("nodes", List.of(root, endNode));

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("10", List.of(mainFlow));
        map.put("20", List.of());
        return map;
    }

    /**
     * The branches a new script starts with. The shared 肯定 / 否定 / 拒绝 words belong to the system keyword
     * library and arrive through inheritance, so "keys" stays empty until the owner adds words of their own.
     */
    private List<Map<String, Object>> defaultBranches(long endNodeId) {
        return List.of(
                defaultBranch(1, "拒绝", "SYS_REFUSE", endNodeId),
                defaultBranch(2, "否定", "SYS_DENY", endNodeId),
                defaultBranch(3, "肯定", "SYS_ACCEPT", endNodeId),
                defaultBranch(4, "未识别", "SYS_UNKNOW", endNodeId)
        );
    }

    private Map<String, Object> defaultBranch(long id, String title, String sysName, long targetNodeId) {
        boolean fallback = "SYS_UNKNOW".equals(sysName);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id);
        b.put("title", title);
        b.put("sysName", sysName);
        b.put("attr", fallback ? "默认" : title);
        b.put("checked", true);
        b.put("locked", fallback);
        b.put("custom", false);
        b.put("useSysKeys", !fallback);
        b.put("keys", "");
        b.put("ask", "");
        b.put("score", "SYS_ACCEPT".equals(sysName) ? 10 : 0);
        b.put("targetNodeId", targetNodeId);
        return b;
    }

    /**
     * How far the system keyword library reaches, counted over the latest saved version of every script of every
     * tenant: the lists are platform-wide, and the admin who edits them owns few of the scripts they change.
     */
    public Map<String, Object> systemKeywordImpact() {
        Set<String> inheritable = Set.of("SYS_ACCEPT", "SYS_DENY", "SYS_REFUSE");
        int scripts = 0;
        int inheriting = 0;
        int detached = 0;
        for (BotScript s : scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .orderByAsc(BotScript::getId))) {
            BotScriptRevision rev = findLatestRevision(s.getId());
            if (rev == null) continue;
            Map<String, Object> flows = readMap(rev.getFlowsJson());
            int before = inheriting + detached;
            for (String key : List.of("10", "20")) {
                for (Map<String, Object> flow : mapList(flows.get(key))) {
                    for (Map<String, Object> node : mapList(flow.get("nodes"))) {
                        for (Map<String, Object> branch : mapList(node.get("branches"))) {
                            if (!inheritable.contains(str(branch.get("sysName"), ""))) continue;
                            if (Boolean.FALSE.equals(branch.get("checked"))) continue;
                            if (Boolean.FALSE.equals(branch.get("useSysKeys"))) {
                                detached++;
                            } else {
                                inheriting++;
                            }
                        }
                    }
                }
            }
            if (inheriting + detached > before) scripts++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scriptCount", scripts);
        out.put("inheritingBranches", inheriting);
        out.put("detachedBranches", detached);
        return out;
    }

    private List<Map<String, Object>> mapList(Object raw) {
        if (!(raw instanceof List<?> items)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> m)) continue;
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), v));
            out.add(copy);
        }
        return out;
    }

    private Map<String, Object> defaultSettings() {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("callTimeout", 45);
        s.put("silenceInterval", 6);
        s.put("maxCallMin", 10);
        s.put("transferTimeout", 25);
        s.put("cacheAccel", "on");
        s.put("assistantHangup", true);
        s.put("enhancedDetect", true);
        s.put("hangupTime", 8);
        // The three values the editor offers a fixed list for: a default outside it shows as a blank select or a raw number
        s.put("backVoice", "无背景音");
        s.put("backVolume", 0);
        s.put("denoiseLevel", 2);
        s.put("neuralDenoise", true);
        s.put("globalSpeed", 1004);
        s.put("keywordMode", "zh");
        s.put("asrStartSentence", 1);
        s.put("tvHangup", "off");
        s.put("hotwords", List.of("本科", "志愿", "微信"));
        s.put("waitUserFirst", false);
        s.put("acceptInterrupt", "allow");
        s.put("defaultGrade", "C类(很少)");
        s.put("audioMode", "hybrid");
        s.put("selectedVoice", "晓悦 · 亲和女声");
        s.put("voiceSpeed", 1.0);
        s.put("voiceVolume", 100);
        s.put("llmEnabled", false);
        s.put("llmProvider", "deepseek");
        s.put("llmMap", "按默认节点分支流转");
        s.put("llmPrompt", "你是专业友好的企业外呼顾问，回复简洁自然。");
        s.put("analysisEnabled", true);
        s.put("analysisMinDuration", 15);
        s.put("analysisMinRounds", 2);
        s.put("analysisPrompt", "请综合对话判断客户意向等级并给出下一步跟进建议。");
        s.put("analysisOutput", "意向等级 / 核心诉求 / 跟进建议");
        s.put("hangupKeywords", "投诉,12315,骚扰");
        return s;
    }

    private List<Map<String, Object>> defaultAfterCallRules() {
        return List.of(
                Map.of("id", 1, "grade", "A类(较强)", "hits", 0, "conditions", List.of(
                        Map.of("field", "肯定次数", "op", ">=", "value", "1"),
                        Map.of("field", "对话轮次", "op", ">=", "value", "2")
                )),
                Map.of("id", 2, "grade", "B类(一般)", "hits", 0, "conditions", List.of(
                        Map.of("field", "命中业务问题", "op", ">=", "value", "1")
                ))
        );
    }

    private Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private List<Map<String, Object>> readList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            throw new IllegalStateException("JSON serialize failed", e);
        }
    }

    private Long toLong(Object v, Long def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(v).trim();
            return s.isEmpty() ? def : Long.parseLong(s);
        } catch (Exception e) {
            return def;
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

    private boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private String truncateStr(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
