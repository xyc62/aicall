package com.aicall.module.dial.controller;

import com.aicall.common.R;
import com.aicall.module.dial.service.CallRecordService;
import com.aicall.security.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class CallRecordController {
    private final CallRecordService recordService;

    public CallRecordController(CallRecordService recordService) {
        this.recordService = recordService;
    }

    @GetMapping("/calls/records")
    public R<Map<String, Object>> listRecords(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String grade,
            @RequestParam(defaultValue = "") String direction,
            @RequestParam(required = false) Boolean markedValid,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            HttpServletRequest req
    ) {
        int effectivePage = page == null ? 1 : Math.max(1, page);
        int effectiveSize = pageSize != null ? pageSize : limit;
        return R.ok(recordService.listRecords(AuthContext.get(req), q, grade, direction, markedValid, effectivePage, effectiveSize, startTime, endTime));
    }

    @GetMapping("/calls/records/{callUuid}")
    public R<Map<String, Object>> getRecordDetail(@PathVariable String callUuid, HttpServletRequest req) {
        return R.ok(recordService.getRecordDetail(AuthContext.get(req), callUuid));
    }

    @PostMapping("/calls/records/{callUuid}/mark-valid")
    public R<Map<String, Object>> markValid(
            @PathVariable String callUuid,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        boolean valid = body == null || !Boolean.FALSE.equals(body.get("valid"));
        return R.ok(recordService.markRecordValid(AuthContext.get(req), callUuid, valid));
    }

    @GetMapping("/calls/records/export")
    public ResponseEntity<byte[]> exportCsv(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String grade,
            @RequestParam(defaultValue = "") String direction,
            @RequestParam(required = false) Boolean markedValid,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            HttpServletRequest req
    ) {
        String csv = recordService.exportRecordsCsv(AuthContext.get(req), q, grade, direction, markedValid, startTime, endTime);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"call-records.csv\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.getBytes(StandardCharsets.UTF_8));
    }

    @GetMapping("/calls/records/{callUuid}/audio")
    public ResponseEntity<byte[]> streamAudio(@PathVariable String callUuid, HttpServletRequest req) {
        // Served as whatever the recording really is (the runtime's WAV, or Chitu's MP3/WAV/OGG once synced)
        CallRecordService.AudioPayload audio = recordService.getRecordingAudioPayload(AuthContext.get(req), callUuid);
        String safeName = callUuid.replaceAll("[^A-Za-z0-9_-]", "");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + safeName + "." + audio.extension() + "\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType(audio.contentType()))
                .body(audio.bytes());
    }

    @GetMapping("/calls/records/{callUuid}/turns/{turnId}/audio")
    public ResponseEntity<byte[]> streamTurnAudio(
            @PathVariable String callUuid,
            @PathVariable Long turnId,
            HttpServletRequest req
    ) {
        CallRecordService.AudioPayload audio = recordService.getTurnAudioPayload(AuthContext.get(req), callUuid, turnId);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"turn-" + turnId + ".wav\"")
                .header(HttpHeaders.CACHE_CONTROL, "no-store, no-cache, must-revalidate, max-age=0")
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.parseMediaType("audio/wav"))
                .body(audio.bytes());
    }

    @GetMapping("/stats/dashboard")
    public R<Map<String, Object>> dashboardStats(HttpServletRequest req) {
        return R.ok(recordService.getDashboardStats(AuthContext.get(req)));
    }
}
