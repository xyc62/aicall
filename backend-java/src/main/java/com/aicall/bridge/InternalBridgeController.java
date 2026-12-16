package com.aicall.bridge;

import com.aicall.common.R;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.mapper.VoiceProfileMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.module.inbound.service.InboundService;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Internal endpoints called exclusively by Python voice-runtime (protected by X-Internal-Token).
 */
@RestController
@RequestMapping("/internal/v1")
public class InternalBridgeController {
    private static final Logger log = LoggerFactory.getLogger(InternalBridgeController.class);

    private final InfraSyncService infraSyncService;
    private final VoiceProfileMapper voiceMapper;
    private final AuditLogService auditLogService;
    private final LiveCallService liveCallService;
    private final InboundService inboundService;

    public InternalBridgeController(
            InfraSyncService infraSyncService,
            VoiceProfileMapper voiceMapper,
            AuditLogService auditLogService,
            LiveCallService liveCallService,
            InboundService inboundService
    ) {
        this.infraSyncService = infraSyncService;
        this.voiceMapper = voiceMapper;
        this.auditLogService = auditLogService;
        this.liveCallService = liveCallService;
        this.inboundService = inboundService;
    }

    @GetMapping("/bootstrap")
    public R<Map<String, Object>> bootstrap() {
        Map<String, Object> payload = infraSyncService.buildBootstrapPayload();
        List<?> lines = (List<?>) payload.getOrDefault("lines", List.of());
        auditLogService.record("voice-runtime", "RUNTIME_BOOTSTRAP", "runtime", "voice-runtime",
                "语音执行面完成冷启动握手（版本 v" + payload.get("infraVersion") + "，下发 " + lines.size() + " 条线路）");
        return R.ok(payload);
    }

    @PostMapping("/callbacks/events")
    public R<Map<String, Object>> receiveEvent(@RequestBody Map<String, Object> event) {
        String eventId = String.valueOf(event.getOrDefault("eventId", UUID.randomUUID().toString()));
        String type = String.valueOf(event.getOrDefault("type", "unknown"));
        log.info("Received voice-runtime event: id={} type={}", eventId, type);

        if ("pregen.completed".equals(type) && event.get("voiceId") != null) {
            try {
                long voiceId = Long.parseLong(String.valueOf(event.get("voiceId")));
                VoiceProfile vp = voiceMapper.selectById(voiceId);
                if (vp != null) {
                    String status = String.valueOf(event.getOrDefault("status", "completed"));
                    int total = vp.getPregenTotal() == null || vp.getPregenTotal() <= 0 ? 42 : vp.getPregenTotal();
                    LambdaUpdateWrapper<VoiceProfile> uw = new LambdaUpdateWrapper<VoiceProfile>()
                            .eq(VoiceProfile::getId, voiceId)
                            .set(VoiceProfile::getPregenTotal, total)
                            .set(VoiceProfile::getPregenRunning, 0)
                            .set(VoiceProfile::getUpdatedAt, LocalDateTime.now());
                    if (!"failed".equalsIgnoreCase(status)) {
                        uw.set(VoiceProfile::getPregenDone, total);
                    }
                    voiceMapper.update(null, uw);
                }
            } catch (Exception ex) {
                log.warn("Failed to process pregen.completed callback: {}", ex.getMessage());
            }
        } else if (type.startsWith("call.")) {
            liveCallService.handleRuntimeEvent(type, event);
        }
        return R.ok(Map.of("ack", true, "eventId", eventId, "type", type));
    }

    /**
     * Called by Python voice-runtime when an unsolicited inbound WS media stream connects to /media/ingest.
     */
    @PostMapping("/callbacks/inbound-connect")
    public R<Map<String, Object>> inboundConnect(@RequestBody Map<String, Object> body) {
        String extCallId = body.get("externalCallId") == null ? "" : String.valueOf(body.get("externalCallId")).trim();
        String ext = body.get("ext") == null ? "" : String.valueOf(body.get("ext")).trim();
        String peer = body.get("peer") == null ? "" : String.valueOf(body.get("peer")).trim();
        return R.ok(inboundService.acceptRealInboundWs(extCallId, ext, peer));
    }
}
