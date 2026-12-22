package com.aicall.module.admin.controller;

import com.aicall.bridge.InfraSyncService;
import com.aicall.common.R;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.DialogueKeywordService;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.module.bot.service.BotScriptService;
import com.aicall.security.AuthContext;
import com.aicall.security.RequireSuperAdmin;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin side of the system keyword library. A save reaches live calls at once through the infra sync, so the
 * response always says how many scripts and branches the lists apply to.
 */
@RestController
@RequestMapping("/api/v1/admin/dialogue-keywords")
@RequireSuperAdmin
public class AdminDialogueKeywordController {
    private final DialogueKeywordService keywordService;
    private final SystemConfigService configService;
    private final BotScriptService botScriptService;
    private final InfraSyncService infraSyncService;
    private final AuditLogService auditLogService;

    public AdminDialogueKeywordController(
            DialogueKeywordService keywordService,
            SystemConfigService configService,
            BotScriptService botScriptService,
            InfraSyncService infraSyncService,
            AuditLogService auditLogService
    ) {
        this.keywordService = keywordService;
        this.configService = configService;
        this.botScriptService = botScriptService;
        this.infraSyncService = infraSyncService;
        this.auditLogService = auditLogService;
    }

    @GetMapping
    public R<Map<String, Object>> get() {
        return R.ok(view(keywordService.current(), null));
    }

    @PutMapping
    public R<Map<String, Object>> update(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest httpReq) {
        String operator = AuthContext.get(httpReq).username();
        Map<String, Object> saved = keywordService.update(body, operator);
        Map<String, Object> sync = infraSyncService.syncAll();
        boolean enabled = !Boolean.FALSE.equals(saved.get("enabled"));
        auditLogService.record(operator, "CONFIG_UPDATE", "config", DialogueKeywordService.SECTION,
                (enabled ? "更新" : "停用") + "系统关键词词表：肯定 " + size(saved, "accept")
                        + " / 否定 " + size(saved, "deny") + " / 拒绝 " + size(saved, "refuse"));
        return R.ok(view(saved, sync));
    }

    private Map<String, Object> view(Map<String, Object> library, Map<String, Object> sync) {
        Map<String, Object> meta = configService.getMaskedSection(DialogueKeywordService.SECTION);
        Map<String, Object> out = new LinkedHashMap<>(library);
        out.put("updatedBy", meta.get("updatedBy"));
        out.put("updatedAt", meta.get("updatedAt"));
        out.put("notes", DialogueKeywordService.review(library));
        out.put("impact", botScriptService.systemKeywordImpact());
        out.put("defaults", DialogueKeywordService.INITIAL_WORDS);
        if (sync != null) out.put("runtimeSync", sync);
        return out;
    }

    private static int size(Map<String, Object> library, String category) {
        return library.get(category) instanceof List<?> words ? words.size() : 0;
    }
}
