package com.aicall.module.admin.controller;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.R;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.service.VoiceProfileService;
import com.aicall.security.AuthContext;
import com.aicall.security.RequireAdmin;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/admin/voices")
@RequireAdmin
public class AdminVoiceController {
    private final VoiceProfileService voiceService;

    public AdminVoiceController(VoiceProfileService voiceService) {
        this.voiceService = voiceService;
    }

    public record ReviewReq(@NotBlank String action, String note) {}

    @GetMapping
    public R<List<VoiceProfile>> list(HttpServletRequest httpReq) {
        return R.ok(voiceService.listByTenant(AuthContext.get(httpReq).tenantId()));
    }

    @PostMapping
    public R<Map<String, Object>> create(
            @RequestBody VoiceProfileService.CreateVoiceReq req,
            HttpServletRequest httpReq
    ) {
        return R.ok(voiceService.createAndUpload(AuthContext.get(httpReq), req, true));
    }

    @PostMapping("/{id}/review")
    public R<Map<String, Object>> review(
            @PathVariable Long id,
            @Valid @RequestBody ReviewReq req,
            HttpServletRequest httpReq
    ) {
        return R.ok(voiceService.review(AuthContext.get(httpReq), id, req.action(), req.note()));
    }

    @PostMapping("/{id}/pregen")
    public R<Map<String, Object>> triggerPregen(@PathVariable Long id, HttpServletRequest httpReq) {
        return R.ok(voiceService.triggerPregen(AuthContext.get(httpReq), id));
    }

    @GetMapping("/{id}/preview")
    public ResponseEntity<byte[]> preview(
            @PathVariable Long id,
            @RequestParam(defaultValue = "auto") String kind,
            HttpServletRequest httpReq
    ) {
        VoiceRuntimeClient.AudioPayload audio = voiceService.preview(AuthContext.get(httpReq), id, kind, true);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"voice-" + id + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .contentType(MediaType.parseMediaType(audio.contentType()))
                .body(audio.bytes());
    }

    @DeleteMapping("/{id}")
    public R<Map<String, Object>> delete(@PathVariable Long id, HttpServletRequest httpReq) {
        return R.ok(voiceService.delete(AuthContext.get(httpReq), id));
    }
}
