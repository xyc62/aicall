package com.aicall.module.admin.controller;

import com.aicall.bridge.InfraSyncService;
import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.module.admin.entity.CallBlacklist;
import com.aicall.module.admin.entity.ShieldRule;
import com.aicall.module.admin.mapper.CallBlacklistMapper;
import com.aicall.module.admin.mapper.ShieldRuleMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.security.AuthContext;
import com.aicall.security.RequireAdmin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1")
public class AdminShieldBlacklistController {
    private static final Pattern PHONE_CLEAN_RE = Pattern.compile("[^0-9+]");

    private final ShieldRuleMapper shieldMapper;
    private final CallBlacklistMapper blacklistMapper;
    private final InfraSyncService infraSyncService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public AdminShieldBlacklistController(
            ShieldRuleMapper shieldMapper,
            CallBlacklistMapper blacklistMapper,
            InfraSyncService infraSyncService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper
    ) {
        this.shieldMapper = shieldMapper;
        this.blacklistMapper = blacklistMapper;
        this.infraSyncService = infraSyncService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    public record ShieldCatReq(
            String name,
            String summary,
            Boolean enabled,
            Boolean joinGlobalPool,
            Integer matchValidDays,
            List<String> words
    ) {}

    public record ShieldToggleReq(boolean enabled) {}

    public record CustomWordsReq(List<String> words, Boolean autoBlacklistEnabled) {}

    public record BlacklistAddReq(
            @NotBlank String phones,
            String reason,
            Boolean isGlobal,
            Integer validDays
    ) {}

    // ── 天盾拦截配置 ────────────────────────────────────────────────────

    @GetMapping("/shield")
    public R<Map<String, Object>> getShieldConfig() {
        List<ShieldRule> rules = shieldMapper.selectList(
                new LambdaQueryWrapper<ShieldRule>().orderByAsc(ShieldRule::getId));
        List<Map<String, Object>> sysCategories = new ArrayList<>();
        List<String> customWords = new ArrayList<>();
        boolean autoBlacklistEnabled = true;

        for (ShieldRule r : rules) {
            if ("system_cat".equals(r.getRuleType())) {
                sysCategories.add(toCategoryView(r));
            } else if ("custom_words".equals(r.getRuleType())) {
                customWords = parseWords(r.getWordsJson());
                autoBlacklistEnabled = r.getEnabled() != null && r.getEnabled() == 1;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sysCategories", sysCategories);
        out.put("customWords", customWords);
        out.put("autoBlacklistEnabled", autoBlacklistEnabled);
        return R.ok(out);
    }

    @PutMapping("/shield/categories/{id}/toggle")
    public R<Map<String, Object>> toggleCategory(
            @PathVariable Long id,
            @RequestBody ShieldToggleReq req,
            HttpServletRequest httpReq
    ) {
        ShieldRule r = shieldMapper.selectById(id);
        if (r == null || !"system_cat".equals(r.getRuleType())) {
            throw new BizException(404, "天盾系统词库分类不存在");
        }
        r.setEnabled(req.enabled() ? 1 : 0);
        r.setUpdatedAt(LocalDateTime.now());
        shieldMapper.updateById(r);
        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "SHIELD_TOGGLE", "shield",
                String.valueOf(id), (req.enabled() ? "启用" : "停用") + "天盾词库：" + r.getName());
        return R.ok(toCategoryView(r));
    }

    @PutMapping("/shield/custom-words")
    public R<Map<String, Object>> saveCustomWords(@RequestBody CustomWordsReq req, HttpServletRequest httpReq) {
        List<String> cleaned = cleanWords(req.words());
        ShieldRule row = shieldMapper.selectOne(new LambdaQueryWrapper<ShieldRule>()
                .eq(ShieldRule::getRuleType, "custom_words"));
        if (row == null) {
            row = new ShieldRule();
            row.setTenantId(1L);
            row.setRuleType("custom_words");
            row.setCode("tenant_custom");
            row.setName("专属拦截词库");
            row.setSummary("本账号自定义拦截关键词");
            row.setEnabled(req.autoBlacklistEnabled() == null || req.autoBlacklistEnabled() ? 1 : 0);
            row.setJoinGlobalPool(0);
            row.setMatchValidDays(30);
            row.setWordsJson(toJson(cleaned));
            row.setUpdatedAt(LocalDateTime.now());
            shieldMapper.insert(row);
        } else {
            if (req.autoBlacklistEnabled() != null) {
                row.setEnabled(req.autoBlacklistEnabled() ? 1 : 0);
            }
            row.setWordsJson(toJson(cleaned));
            row.setUpdatedAt(LocalDateTime.now());
            shieldMapper.updateById(row);
        }
        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "SHIELD_CUSTOM_WORDS", "shield",
                String.valueOf(row.getId()), "更新专属拦截词（" + cleaned.size() + " 条）");
        return R.ok(Map.of(
                "customWords", cleaned,
                "autoBlacklistEnabled", row.getEnabled() != null && row.getEnabled() == 1
        ));
    }

    @PostMapping("/admin/shield/categories")
    @RequireAdmin
    public R<Map<String, Object>> createCategory(@RequestBody ShieldCatReq req, HttpServletRequest httpReq) {
        if (req.name() == null || req.name().isBlank()) {
            throw new BizException(422, "词库分类名称不能为空");
        }
        List<String> cleaned = cleanWords(req.words());
        ShieldRule r = new ShieldRule();
        r.setTenantId(1L);
        r.setRuleType("system_cat");
        r.setCode("cat_" + System.currentTimeMillis());
        r.setName(req.name().trim());
        r.setSummary(req.summary() == null ? "" : req.summary().trim());
        r.setEnabled(req.enabled() == null || req.enabled() ? 1 : 0);
        r.setJoinGlobalPool(Boolean.TRUE.equals(req.joinGlobalPool()) ? 1 : 0);
        r.setMatchValidDays(req.matchValidDays() == null ? 30 : Math.max(1, req.matchValidDays()));
        r.setWordsJson(toJson(cleaned));
        r.setUpdatedAt(LocalDateTime.now());
        shieldMapper.insert(r);

        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "SHIELD_CAT_CREATE", "shield",
                String.valueOf(r.getId()), "新增系统词库：" + r.getName());
        return R.ok(toCategoryView(r));
    }

    @PutMapping("/admin/shield/categories/{id}")
    @RequireAdmin
    public R<Map<String, Object>> updateCategory(
            @PathVariable Long id,
            @RequestBody ShieldCatReq req,
            HttpServletRequest httpReq
    ) {
        ShieldRule r = shieldMapper.selectById(id);
        if (r == null || !"system_cat".equals(r.getRuleType())) {
            throw new BizException(404, "天盾系统词库分类不存在");
        }
        if (req.name() != null && !req.name().isBlank()) r.setName(req.name().trim());
        if (req.summary() != null) r.setSummary(req.summary().trim());
        if (req.enabled() != null) r.setEnabled(req.enabled() ? 1 : 0);
        if (req.joinGlobalPool() != null) r.setJoinGlobalPool(req.joinGlobalPool() ? 1 : 0);
        if (req.matchValidDays() != null) r.setMatchValidDays(Math.max(1, req.matchValidDays()));
        if (req.words() != null) r.setWordsJson(toJson(cleanWords(req.words())));
        r.setUpdatedAt(LocalDateTime.now());
        shieldMapper.updateById(r);

        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "SHIELD_CAT_UPDATE", "shield",
                String.valueOf(id), "更新系统词库：" + r.getName());
        return R.ok(toCategoryView(r));
    }

    @DeleteMapping("/admin/shield/categories/{id}")
    @RequireAdmin
    public R<Void> deleteCategory(@PathVariable Long id, HttpServletRequest httpReq) {
        ShieldRule r = shieldMapper.selectById(id);
        if (r == null || !"system_cat".equals(r.getRuleType())) {
            throw new BizException(404, "天盾系统词库分类不存在");
        }
        shieldMapper.deleteById(id);
        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "SHIELD_CAT_DELETE", "shield",
                String.valueOf(id), "删除系统词库：" + r.getName());
        return R.ok();
    }

    // ── 通话黑名单管理 ──────────────────────────────────────────────────

    @GetMapping("/blacklist")
    public R<List<Map<String, Object>>> listBlacklist(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(required = false) Boolean isGlobal
    ) {
        LambdaQueryWrapper<CallBlacklist> qw = new LambdaQueryWrapper<CallBlacklist>()
                .orderByDesc(CallBlacklist::getId);
        if (q != null && !q.isBlank()) {
            String trimmed = q.trim();
            qw.and(w -> w.like(CallBlacklist::getPhone, trimmed).or().like(CallBlacklist::getReason, trimmed));
        }
        if (source != null && !source.isBlank()) {
            qw.eq(CallBlacklist::getSource, source.trim());
        }
        if (isGlobal != null) {
            qw.eq(CallBlacklist::getIsGlobal, isGlobal ? 1 : 0);
        }
        List<CallBlacklist> rows = blacklistMapper.selectList(qw);
        return R.ok(rows.stream().map(this::toBlacklistView).toList());
    }

    @GetMapping("/admin/blacklist")
    @RequireAdmin
    public R<List<Map<String, Object>>> adminListBlacklist(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String source,
            @RequestParam(required = false) Boolean isGlobal
    ) {
        return listBlacklist(q, source, isGlobal);
    }

    @PostMapping("/admin/blacklist")
    @RequireAdmin
    public R<Map<String, Object>> addBlacklist(@Valid @RequestBody BlacklistAddReq req, HttpServletRequest httpReq) {
        String[] parts = req.phones().split("[\\r\\n,，;；\\s]+");
        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        boolean global = Boolean.TRUE.equals(req.isGlobal());
        LocalDateTime expireAt = (req.validDays() != null && req.validDays() > 0)
                ? LocalDateTime.now().plusDays(req.validDays())
                : null;
        String reason = (req.reason() == null || req.reason().isBlank()) ? "管理员手动加黑" : req.reason().trim();

        for (String raw : parts) {
            String phone = PHONE_CLEAN_RE.matcher(raw == null ? "" : raw.trim()).replaceAll("");
            if (phone.length() < 5 || phone.length() > 20) continue;
            boolean exists = blacklistMapper.selectCount(new LambdaQueryWrapper<CallBlacklist>()
                    .eq(CallBlacklist::getPhone, phone)) > 0;
            if (exists) {
                skipped.add(phone);
                continue;
            }
            CallBlacklist item = new CallBlacklist();
            item.setTenantId(1L);
            item.setPhone(phone);
            item.setSource("manual");
            item.setIsGlobal(global ? 1 : 0);
            item.setReason(reason);
            item.setExpireAt(expireAt);
            item.setCreatedAt(LocalDateTime.now());
            blacklistMapper.insert(item);
            added.add(phone);
        }
        if (added.isEmpty() && skipped.isEmpty()) {
            throw new BizException(422, "请输入至少一个有效号码（5-20 位数字）");
        }
        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "BLACKLIST_ADD", "blacklist",
                String.valueOf(added.size()), "批量加黑 " + added.size() + " 条（重复跳过 " + skipped.size() + " 条）");
        return R.ok(Map.of("addedCount", added.size(), "skippedCount", skipped.size(), "added", added));
    }

    @DeleteMapping("/admin/blacklist/{id}")
    @RequireAdmin
    public R<Void> deleteBlacklist(@PathVariable Long id, HttpServletRequest httpReq) {
        CallBlacklist item = blacklistMapper.selectById(id);
        if (item == null) throw new BizException(404, "黑名单记录不存在");
        blacklistMapper.deleteById(id);
        infraSyncService.syncAll();
        auditLogService.record(AuthContext.get(httpReq).username(), "BLACKLIST_DELETE", "blacklist",
                String.valueOf(id), "移出黑名单：" + item.getPhone());
        return R.ok();
    }

    private Map<String, Object> toCategoryView(ShieldRule r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("code", r.getCode());
        m.put("name", r.getName());
        m.put("summary", r.getSummary());
        m.put("enabled", r.getEnabled() != null && r.getEnabled() == 1);
        m.put("joinGlobalPool", r.getJoinGlobalPool() != null && r.getJoinGlobalPool() == 1);
        m.put("matchValidDays", r.getMatchValidDays() == null ? 30 : r.getMatchValidDays());
        m.put("words", parseWords(r.getWordsJson()));
        m.put("updatedAt", r.getUpdatedAt());
        return m;
    }

    private Map<String, Object> toBlacklistView(CallBlacklist b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", b.getId());
        m.put("phone", b.getPhone());
        m.put("source", b.getSource());
        m.put("isGlobal", b.getIsGlobal() != null && b.getIsGlobal() == 1);
        m.put("reason", b.getReason());
        m.put("expireAt", b.getExpireAt());
        m.put("createdAt", b.getCreatedAt());
        return m;
    }

    private List<String> cleanWords(List<String> raw) {
        if (raw == null) return List.of();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String w : raw) {
            if (w != null && !w.trim().isEmpty()) {
                set.add(w.trim());
            }
        }
        return new ArrayList<>(set);
    }

    private List<String> parseWords(String json) {
        try {
            return objectMapper.readValue(json == null ? "[]" : json, new TypeReference<>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private String toJson(Object val) {
        try {
            return objectMapper.writeValueAsString(val);
        } catch (Exception e) {
            return "[]";
        }
    }
}
