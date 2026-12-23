package com.aicall.module.admin.service;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.mapper.VoiceProfileMapper;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

@Service
public class VoiceProfileService {
    private static final Pattern SAFE_USERNAME_RE = Pattern.compile("^[A-Za-z0-9_.@-]{2,64}$");
    private static final Pattern SAFE_PROVIDER_ID_RE = Pattern.compile("^[A-Za-z0-9_.:-]{3,128}$");
    private static final int MAX_BASE64_LEN = 16_800_000;

    private final ConcurrentHashMap<String, Object> versionLocks = new ConcurrentHashMap<>();
    private final VoiceProfileMapper voiceMapper;
    private final SysUserMapper userMapper;
    private final VoiceRuntimeClient runtimeClient;
    private final AuditLogService auditLogService;

    public VoiceProfileService(
            VoiceProfileMapper voiceMapper,
            SysUserMapper userMapper,
            VoiceRuntimeClient runtimeClient,
            AuditLogService auditLogService
    ) {
        this.voiceMapper = voiceMapper;
        this.userMapper = userMapper;
        this.runtimeClient = runtimeClient;
        this.auditLogService = auditLogService;
    }

    public record CreateVoiceReq(
            String username,
            String displayName,
            String providerEngine,
            String source,
            String audioBase64,
            String fileName,
            String mimeType,
            Double durationSec,
            String providerVoiceId,
            String enrollAudioUrl,
            Boolean autoApprove,
            String note
    ) {}

    public List<VoiceProfile> listByTenant(Long tenantId) {
        return voiceMapper.selectList(new LambdaQueryWrapper<VoiceProfile>()
                .eq(VoiceProfile::getTenantId, tenantId)
                .orderByDesc(VoiceProfile::getUpdatedAt)
                .orderByDesc(VoiceProfile::getId));
    }

    public Map<String, Object> createAndUpload(AuthUser actor, CreateVoiceReq req, boolean allowAdminOptions) {
        if (req == null) {
            throw new BizException(422, "请求参数不能为空");
        }
        String audioB64 = trim(req.audioBase64());
        String manualProviderId = trim(req.providerVoiceId());
        String enrollUrl = trim(req.enrollAudioUrl());

        if (audioB64.isEmpty() && manualProviderId.isEmpty() && enrollUrl.isEmpty()) {
            throw new BizException(422, "请至少录制/上传一段克隆参考音频，或填写已有云端复刻音色 ID");
        }
        if (audioB64.length() > MAX_BASE64_LEN) {
            throw new BizException(422, "克隆参考音频文件大小不能超过 12MB");
        }
        if (!manualProviderId.isEmpty() && !SAFE_PROVIDER_ID_RE.matcher(manualProviderId).matches()) {
            throw new BizException(422, "云端复刻音色 ID 格式非法");
        }
        if (!enrollUrl.isEmpty() && !enrollUrl.startsWith("http://") && !enrollUrl.startsWith("https://")) {
            throw new BizException(422, "公网参考音频 URL 必须以 http:// 或 https:// 开头");
        }
        if (enrollUrl.length() > 512) {
            throw new BizException(422, "参考音频 URL 过长");
        }

        String targetUsername = actor.username();
        String fallbackDisplay = actor.displayName() != null && !actor.displayName().isBlank()
                ? actor.displayName() : actor.username();

        if (allowAdminOptions && actor.isAdmin() && !trim(req.username()).isEmpty()) {
            String candidate = trim(req.username());
            if (!SAFE_USERNAME_RE.matcher(candidate).matches()) {
                throw new BizException(422, "归属账号标识仅支持字母、数字、下划线、短横线、@ 或点号");
            }
            SysUser found = userMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getUsername, candidate));
            if (found != null) {
                if (!Objects.equals(found.getTenantId(), actor.tenantId())) {
                    throw new BizException(403, "无权为其他租户账号上传音色");
                }
                targetUsername = found.getUsername();
                fallbackDisplay = found.getDisplayName() != null && !found.getDisplayName().isBlank()
                        ? found.getDisplayName() : found.getUsername();
            } else {
                targetUsername = candidate;
                fallbackDisplay = candidate;
            }
        }

        String displayName = trim(req.displayName());
        if (displayName.isEmpty()) {
            displayName = fallbackDisplay;
        }
        if (displayName.length() > 64) {
            displayName = displayName.substring(0, 64);
        }

        String engine = trim(req.providerEngine()).toLowerCase(Locale.ROOT);
        if (!engine.equals("qianwen") && !engine.equals("local")) {
            engine = "qianwen";
        }

        String source = trim(req.source()).toLowerCase(Locale.ROOT);
        if (!source.equals("mic") && !source.equals("upload") && !source.equals("provider_id")) {
            source = audioB64.isEmpty() ? "provider_id" : "upload";
        }

        // Synchronize per (tenantId, username) so concurrent uploads never collide on versionNo
        VoiceProfile vp;
        int nextVer;
        Object lock = versionLocks.computeIfAbsent(actor.tenantId() + ":" + targetUsername, k -> new Object());
        synchronized (lock) {
            nextVer = nextVersionNo(actor.tenantId(), targetUsername);
            LocalDateTime now = LocalDateTime.now();
            vp = new VoiceProfile();
            vp.setTenantId(actor.tenantId());
            vp.setUsername(targetUsername);
            vp.setDisplayName(displayName);
            vp.setVersionNo(nextVer);
            vp.setStatus("pending");
            vp.setSource(source);
            vp.setProviderEngine(engine);
            vp.setProviderVoiceId(manualProviderId);
            vp.setProviderStatus(manualProviderId.isEmpty() ? "pending" : "ready");
            vp.setSpeechSeconds(req.durationSec() != null && req.durationSec() > 0 ? Math.round(req.durationSec() * 10.0) / 10.0 : 0.0);
            vp.setRefAudioPath("");
            vp.setPregenTotal(42);
            vp.setPregenDone(0);
            vp.setPregenRunning(0);
            vp.setNote(truncate(trim(req.note()), 255));
            vp.setCreatedAt(now);
            vp.setUpdatedAt(now);
            voiceMapper.insert(vp);
        }

        String enrollDetail = manualProviderId.isEmpty() ? "参考样本已保存" : "已绑定已有云端复刻音色 ID";
        boolean enrollFailed = false;
        boolean wantAutoApprove = allowAdminOptions && actor.isAdmin() && Boolean.TRUE.equals(req.autoApprove());

        try {
            if (!audioB64.isEmpty() || !enrollUrl.isEmpty()) {
                Map<String, Object> runtimeReq = new LinkedHashMap<>();
                runtimeReq.put("audioBase64", audioB64);
                runtimeReq.put("fileName", trim(req.fileName()).isEmpty() ? "reference.wav" : trim(req.fileName()));
                runtimeReq.put("mimeType", trim(req.mimeType()).isEmpty() ? "audio/wav" : trim(req.mimeType()));
                runtimeReq.put("durationSec", vp.getSpeechSeconds());
                runtimeReq.put("providerEngine", engine);
                runtimeReq.put("providerVoiceId", manualProviderId);
                runtimeReq.put("enrollAudioUrl", enrollUrl);
                runtimeReq.put("prefix", targetUsername + "v" + nextVer);
                Map<String, Object> uploadRes = runtimeClient.uploadVoiceReference(vp.getId(), runtimeReq);

                String refPath = str(uploadRes.get("refAudioPath"));
                if (!refPath.isEmpty()) {
                    vp.setRefAudioPath(refPath);
                }
                if (uploadRes.get("speechSeconds") instanceof Number n && n.doubleValue() > 0) {
                    vp.setSpeechSeconds(Math.round(n.doubleValue() * 10.0) / 10.0);
                }
                String resolvedProviderId = str(uploadRes.get("providerVoiceId"));
                if (!resolvedProviderId.isEmpty()) {
                    vp.setProviderVoiceId(resolvedProviderId);
                }
                String pStatus = str(uploadRes.get("providerStatus"));
                if (!pStatus.isEmpty()) {
                    vp.setProviderStatus(pStatus);
                }
                String detail = str(uploadRes.get("enrollDetail"));
                if (!detail.isEmpty()) {
                    enrollDetail = detail;
                }

                // Pure remote-URL enrollment (no local audio & no manual providerVoiceId): reject if cloud enrollment did not return a voice ID
                if (audioB64.isEmpty() && manualProviderId.isEmpty() && resolvedProviderId.isEmpty()) {
                    throw new BizException(422, enrollDetail.isEmpty() ? "千问云端复刻注册失败，请检查 API Key 与公网音频 URL" : enrollDetail);
                }
                if ("failed".equalsIgnoreCase(pStatus)) {
                    enrollFailed = true;
                    wantAutoApprove = false;
                }
            }

            // Persist all final fields (and pregenRunning=1 if autoApprove) BEFORE dispatching async pregen (eliminates P0 callback race!)
            if (wantAutoApprove) {
                vp.setStatus("approved");
                vp.setPregenDone(0);
                vp.setPregenRunning(1);
            }
            vp.setUpdatedAt(LocalDateTime.now());
            voiceMapper.updateById(vp);
        } catch (RuntimeException ex) {
            voiceMapper.deleteById(vp.getId());
            runtimeClient.deleteVoiceAssetsSafe(vp.getId());
            throw ex;
        }

        Map<String, Object> pregenRes = Map.of("accepted", false);
        if (wantAutoApprove) {
            pregenRes = runtimeClient.triggerPregenSafe(buildPregenPayload(vp));
            if (!Boolean.TRUE.equals(pregenRes.get("accepted"))) {
                clearPregenRunningAtomic(vp.getId());
                vp.setPregenRunning(0);
            }
        }

        auditLogService.record(
                actor.username(),
                "VOICE_CREATE",
                "voice",
                String.valueOf(vp.getId()),
                "创建克隆音色 " + vp.getDisplayName() + " (" + vp.getUsername() + " v" + vp.getVersionNo() + ", " + vp.getStatus() + ")"
        );

        VoiceProfile latest = voiceMapper.selectById(vp.getId());
        VoiceProfile resultVp = latest != null ? latest : vp;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("voice", resultVp);
        out.put("voiceCode", resolveCloneVoiceCode(resultVp));
        out.put("enrollDetail", enrollDetail);
        out.put("enrollFailed", enrollFailed);
        out.put("pregen", pregenRes);
        return out;
    }

    public Map<String, Object> review(AuthUser actor, Long id, String action, String note) {
        VoiceProfile vp = requireTenantVoice(actor.tenantId(), id);
        String act = trim(action).toLowerCase(Locale.ROOT);
        if (!act.equals("approve") && !act.equals("reject")) {
            throw new BizException(422, "action 仅支持 approve 或 reject");
        }
        boolean approved = act.equals("approve");
        vp.setStatus(approved ? "approved" : "rejected");
        if (note != null) {
            vp.setNote(truncate(note.trim(), 255));
        }
        vp.setPregenRunning(approved ? 1 : 0);
        vp.setUpdatedAt(LocalDateTime.now());
        // Persist DB BEFORE calling runtime pregen so fast pregen.completed callbacks are never overwritten!
        voiceMapper.updateById(vp);

        Map<String, Object> pregenRes = Map.of("accepted", false);
        if (approved) {
            pregenRes = runtimeClient.triggerPregenSafe(buildPregenPayload(vp));
            if (!Boolean.TRUE.equals(pregenRes.get("accepted"))) {
                clearPregenRunningAtomic(vp.getId());
                vp.setPregenRunning(0);
            }
        }
        auditLogService.record(actor.username(), "VOICE_" + act.toUpperCase(Locale.ROOT),
                "voice", String.valueOf(id), vp.getDisplayName() + " (" + vp.getUsername() + " v" + vp.getVersionNo() + ")");
        VoiceProfile latest = voiceMapper.selectById(id);
        return Map.of("voice", latest != null ? latest : vp, "pregen", pregenRes);
    }

    public Map<String, Object> triggerPregen(AuthUser actor, Long id) {
        VoiceProfile vp = requireTenantVoice(actor.tenantId(), id);
        if (!"approved".equals(vp.getStatus())) {
            throw new BizException(422, "仅审核通过的音色允许触发预生成");
        }
        if (vp.getPregenRunning() != null && vp.getPregenRunning() == 1) {
            throw new BizException(409, "该音色预生成任务已在运行中，请勿重复提交");
        }
        // Atomic mark pregenRunning=1 BEFORE triggering runtime
        voiceMapper.update(null, new LambdaUpdateWrapper<VoiceProfile>()
                .eq(VoiceProfile::getId, id)
                .set(VoiceProfile::getPregenRunning, 1)
                .set(VoiceProfile::getUpdatedAt, LocalDateTime.now()));

        Map<String, Object> res = runtimeClient.triggerPregenSafe(buildPregenPayload(vp));
        if (!Boolean.TRUE.equals(res.get("accepted"))) {
            clearPregenRunningAtomic(id);
        }
        auditLogService.record(actor.username(), "VOICE_PREGEN",
                "voice", String.valueOf(id), "触发预生成 " + vp.getDisplayName() + " v" + vp.getVersionNo());
        VoiceProfile latest = voiceMapper.selectById(id);
        return Map.of("voice", latest != null ? latest : vp, "pregen", res);
    }

    public VoiceRuntimeClient.AudioPayload preview(AuthUser actor, Long id, String kind, boolean adminScope) {
        VoiceProfile vp = requireTenantVoice(actor.tenantId(), id);
        if (!adminScope && !actor.isAdmin()
                && !"approved".equals(vp.getStatus())
                && !Objects.equals(vp.getUsername(), actor.username())) {
            throw new BizException(403, "无权试听该未审核克隆音色");
        }
        String safeKind = trim(kind).toLowerCase(Locale.ROOT);
        if (!safeKind.equals("auto") && !safeKind.equals("ref") && !safeKind.equals("synth")) {
            safeKind = "auto";
        }
        return runtimeClient.fetchVoicePreviewAudio(id, resolveCloneVoiceCode(vp), safeKind);
    }

    public Map<String, Object> delete(AuthUser actor, Long id) {
        VoiceProfile vp = requireTenantVoice(actor.tenantId(), id);
        voiceMapper.deleteById(id);
        runtimeClient.deleteVoiceAssetsSafe(id);
        auditLogService.record(actor.username(), "VOICE_DELETE",
                "voice", String.valueOf(id), "删除克隆音色 " + vp.getDisplayName() + " (" + vp.getUsername() + " v" + vp.getVersionNo() + ")");
        return Map.of("deleted", true, "id", id);
    }

    public String resolveCloneVoiceCode(VoiceProfile v) {
        if (v.getProviderVoiceId() != null && !v.getProviderVoiceId().isBlank()) {
            return v.getProviderVoiceId().trim();
        }
        return "clone:" + v.getUsername() + ":v" + (v.getVersionNo() == null ? 1 : v.getVersionNo());
    }

    private void clearPregenRunningAtomic(Long voiceId) {
        voiceMapper.update(null, new LambdaUpdateWrapper<VoiceProfile>()
                .eq(VoiceProfile::getId, voiceId)
                .set(VoiceProfile::getPregenRunning, 0)
                .set(VoiceProfile::getUpdatedAt, LocalDateTime.now()));
    }

    private VoiceProfile requireTenantVoice(Long tenantId, Long id) {
        VoiceProfile vp = voiceMapper.selectById(id);
        if (vp == null || !Objects.equals(vp.getTenantId(), tenantId)) {
            throw new BizException(404, "音色记录不存在");
        }
        return vp;
    }

    private int nextVersionNo(Long tenantId, String username) {
        List<VoiceProfile> existing = voiceMapper.selectList(new LambdaQueryWrapper<VoiceProfile>()
                .eq(VoiceProfile::getTenantId, tenantId)
                .eq(VoiceProfile::getUsername, username));
        int max = 0;
        for (VoiceProfile item : existing) {
            if (item.getVersionNo() != null && item.getVersionNo() > max) {
                max = item.getVersionNo();
            }
        }
        return max + 1;
    }

    private Map<String, Object> buildPregenPayload(VoiceProfile vp) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("voiceId", vp.getId());
        payload.put("username", vp.getUsername());
        payload.put("versionNo", vp.getVersionNo());
        payload.put("providerEngine", vp.getProviderEngine());
        payload.put("voiceCode", resolveCloneVoiceCode(vp));
        return payload;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
