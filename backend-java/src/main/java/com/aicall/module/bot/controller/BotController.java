package com.aicall.module.bot.controller;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.R;
import com.aicall.module.admin.service.DialogueKeywordService;
import com.aicall.module.admin.service.VoiceProfileService;
import com.aicall.module.bot.service.BotScriptService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.RequireAdmin;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/bot")
public class BotController {
    private final BotScriptService botService;
    private final VoiceProfileService voiceProfileService;
    private final DialogueKeywordService dialogueKeywordService;

    public BotController(
            BotScriptService botService,
            VoiceProfileService voiceProfileService,
            DialogueKeywordService dialogueKeywordService
    ) {
        this.botService = botService;
        this.voiceProfileService = voiceProfileService;
        this.dialogueKeywordService = dialogueKeywordService;
    }

    /** The shared 肯定 / 否定 / 拒绝 words, read-only, for whoever configures script branches. */
    @GetMapping("/system-keywords")
    public R<Map<String, Object>> systemKeywords() {
        return R.ok(dialogueKeywordService.current());
    }

    @GetMapping("/groups")
    public R<List<Map<String, Object>>> listGroups(HttpServletRequest req) {
        return R.ok(botService.listGroups(AuthContext.get(req)));
    }

    @RequireAdmin
    @PostMapping("/groups")
    public R<Map<String, Object>> createGroup(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String name = body == null || body.get("name") == null ? "" : String.valueOf(body.get("name"));
        return R.ok(botService.createGroup(AuthContext.get(req), name));
    }

    @RequireAdmin
    @DeleteMapping("/groups/{id}")
    public R<Map<String, Object>> deleteGroup(@PathVariable Long id, HttpServletRequest req) {
        botService.deleteGroup(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    @GetMapping("/scripts")
    public R<List<Map<String, Object>>> listScripts(HttpServletRequest req) {
        return R.ok(botService.listScripts(AuthContext.get(req)));
    }

    @PostMapping("/scripts")
    public R<Map<String, Object>> createScript(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(botService.createScript(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @GetMapping("/scripts/{id}")
    public R<Map<String, Object>> getWorkspace(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.getWorkspace(AuthContext.get(req), id));
    }

    @PutMapping("/scripts/{id}/workspace")
    public R<Map<String, Object>> saveWorkspace(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.saveWorkspace(AuthContext.get(req), id, body == null ? Map.of() : body));
    }

    @RequireAdmin
    @PostMapping("/scripts/{id}/enable")
    public R<Map<String, Object>> enableScript(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.enableScript(AuthContext.get(req), id));
    }

    @PostMapping("/scripts/{id}/reload")
    public R<Map<String, Object>> reloadScript(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.compileAndReload(AuthContext.get(req), id, false));
    }

    @RequireAdmin
    @PostMapping("/scripts/{id}/publish")
    public R<Map<String, Object>> publishScript(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.compileAndReload(AuthContext.get(req), id, true));
    }

    @RequireAdmin
    @PostMapping("/scripts/{id}/approve")
    public R<Map<String, Object>> approveScript(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.approveScript(AuthContext.get(req), id));
    }

    @RequireAdmin
    @PostMapping("/scripts/{id}/reject")
    public R<Map<String, Object>> rejectScript(@PathVariable Long id, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        String reason = body == null || body.get("reason") == null ? "" : String.valueOf(body.get("reason"));
        return R.ok(botService.rejectScript(AuthContext.get(req), id, reason));
    }

    @PostMapping("/scripts/{id}/submit-review")
    public R<Map<String, Object>> submitReview(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.submitScriptForReview(AuthContext.get(req), id));
    }

    @GetMapping("/scripts/{id}/export")
    public R<Map<String, Object>> exportScript(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.exportScript(AuthContext.get(req), id));
    }

    @PostMapping("/scripts/import")
    public R<Map<String, Object>> importScript(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(botService.importScript(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @DeleteMapping("/scripts/{id}")
    public R<Map<String, Object>> deleteScript(@PathVariable Long id, HttpServletRequest req) {
        botService.deleteScript(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    @GetMapping("/semantic-labels")
    public R<List<Map<String, Object>>> listLabels(HttpServletRequest req) {
        return R.ok(botService.listSemanticLabels(AuthContext.get(req)));
    }

    @RequireAdmin
    @PostMapping("/semantic-labels")
    public R<Map<String, Object>> createLabel(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String name = body == null || body.get("name") == null ? "" : String.valueOf(body.get("name"));
        String keys = body == null || body.get("keys") == null ? "" : String.valueOf(body.get("keys"));
        return R.ok(botService.createSemanticLabel(AuthContext.get(req), name, keys));
    }

    @RequireAdmin
    @DeleteMapping("/semantic-labels/{id}")
    public R<Map<String, Object>> deleteLabel(@PathVariable Long id, HttpServletRequest req) {
        botService.deleteSemanticLabel(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    @PostMapping("/scripts/{id}/sim/start")
    public R<Map<String, Object>> simStart(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.startSimulation(AuthContext.get(req), id, body));
    }

    @PostMapping("/scripts/{id}/sim/turn")
    public R<Map<String, Object>> simTurn(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.stepSimulation(AuthContext.get(req), id, body));
    }

    @PostMapping("/scripts/{id}/sim/batch")
    public R<Map<String, Object>> simBatch(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.runAntiJumpBatch(AuthContext.get(req), id, body));
    }

    @GetMapping("/scripts/{id}/train-history")
    public R<List<Map<String, Object>>> trainHistory(@PathVariable Long id, HttpServletRequest req) {
        AuthUser user = AuthContext.get(req);
        return R.ok(botService.listTrainHistory(user, id));
    }

    @GetMapping("/voices")
    public R<List<Map<String, Object>>> listAvailableCloneVoices(HttpServletRequest req) {
        return R.ok(botService.listAvailableCloneVoices(AuthContext.get(req)));
    }

    @PostMapping("/voices")
    public R<Map<String, Object>> uploadCloneVoice(
            @RequestBody VoiceProfileService.CreateVoiceReq body,
            HttpServletRequest req
    ) {
        AuthUser user = AuthContext.get(req);
        return R.ok(voiceProfileService.createAndUpload(user, body, user.isAdmin()));
    }

    @GetMapping("/voices/{id}/preview")
    public ResponseEntity<byte[]> previewCloneVoice(
            @PathVariable Long id,
            @RequestParam(defaultValue = "auto") String kind,
            HttpServletRequest req
    ) {
        VoiceRuntimeClient.AudioPayload audio = voiceProfileService.preview(AuthContext.get(req), id, kind, false);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"voice-" + id + "\"")
                .contentType(MediaType.parseMediaType(audio.contentType()))
                .body(audio.bytes());
    }

    @GetMapping("/scripts/{id}/audio")
    public R<Map<String, Object>> listScriptAudio(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(botService.listScriptAudio(AuthContext.get(req), id));
    }

    @GetMapping("/scripts/{id}/audio/{itemKey}")
    public ResponseEntity<byte[]> streamScriptAudio(
            @PathVariable Long id,
            @PathVariable String itemKey,
            HttpServletRequest req
    ) {
        VoiceRuntimeClient.AudioPayload audio = botService.fetchScriptAudio(AuthContext.get(req), id, itemKey);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + itemKey + "\"")
                .contentType(MediaType.parseMediaType(audio.contentType()))
                .body(audio.bytes());
    }

    @PostMapping("/scripts/{id}/audio/{itemKey}/synthesize")
    public R<Map<String, Object>> synthesizeScriptAudio(
            @PathVariable Long id,
            @PathVariable String itemKey,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.synthesizeScriptAudio(AuthContext.get(req), id, itemKey, body));
    }

    @PostMapping("/scripts/{id}/audio/{itemKey}/upload")
    public R<Map<String, Object>> uploadScriptAudio(
            @PathVariable Long id,
            @PathVariable String itemKey,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(botService.uploadScriptAudio(AuthContext.get(req), id, itemKey, body));
    }

    @DeleteMapping("/scripts/{id}/audio/{itemKey}")
    public R<Map<String, Object>> deleteScriptAudio(
            @PathVariable Long id,
            @PathVariable String itemKey,
            HttpServletRequest req
    ) {
        return R.ok(botService.deleteScriptAudio(AuthContext.get(req), id, itemKey));
    }
}
