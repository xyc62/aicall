package com.aicall.bridge;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class VoiceRuntimeClient {
    private static final Logger log = LoggerFactory.getLogger(VoiceRuntimeClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final RestClient restClient;
    private final RestClient mediaRestClient;

    public VoiceRuntimeClient(
            @Qualifier("voiceRuntimeRestClient") RestClient voiceRuntimeRestClient,
            @Qualifier("voiceRuntimeMediaRestClient") RestClient voiceRuntimeMediaRestClient
    ) {
        this.restClient = voiceRuntimeRestClient;
        this.mediaRestClient = voiceRuntimeMediaRestClient;
    }

    public Map<String, Object> getMetricsSafe() {
        try {
            Map<String, Object> res = restClient.get()
                    .uri("/internal/v1/metrics")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (res != null) {
                Map<String, Object> copy = new LinkedHashMap<>(res);
                copy.put("online", true);
                return copy;
            }
        } catch (Exception e) {
            log.debug("voice-runtime metrics unavailable: {}", safeMsg(e));
        }
        Map<String, Object> offline = new LinkedHashMap<>();
        offline.put("online", false);
        offline.put("detail", "voice-runtime 暂未连接");
        return offline;
    }

    public Map<String, Object> reloadInfraSafe(Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/infra/reload")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("synced", true);
        } catch (Exception e) {
            log.warn("voice-runtime infra reload skipped (offline or error): {}", safeMsg(e));
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("synced", false);
            fallback.put("reason", safeMsg(e));
            return fallback;
        }
    }

    public Map<String, Object> probeHealth(String target, Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/health/{target}", target)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", false, "detail", "空响应");
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("ok", false);
            err.put("target", target);
            err.put("detail", "无法连接 voice-runtime: " + safeMsg(e));
            return err;
        }
    }

    public Map<String, Object> triggerPregenSafe(Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/voices/pregen")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("accepted", true);
        } catch (Exception e) {
            log.warn("voice-runtime pregen trigger failed: {}", safeMsg(e));
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("accepted", false);
            fallback.put("detail", safeMsg(e));
            return fallback;
        }
    }

    public Map<String, Object> loadCompiledScriptSafe(Map<String, Object> compiledGraph) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/scripts/load")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(compiledGraph)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("loaded", true);
        } catch (Exception e) {
            log.warn("voice-runtime script load skipped (offline or error): {}", safeMsg(e));
            Map<String, Object> fallback = new LinkedHashMap<>();
            fallback.put("loaded", false);
            fallback.put("detail", "语音执行面暂未连接");
            return fallback;
        }
    }

    public void evictScriptSafe(Long scriptId) {
        if (scriptId == null) return;
        try {
            restClient.delete()
                    .uri("/internal/v1/scripts/{id}", scriptId)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.debug("voice-runtime script evict skipped for {}: {}", scriptId, safeMsg(e));
        }
    }

    public Map<String, Object> simStart(Map<String, Object> payload) {
        return postInternalRequired("/internal/v1/sim/start", payload);
    }

    public Map<String, Object> simTurn(Map<String, Object> payload) {
        return postInternalRequired("/internal/v1/sim/turn", payload);
    }

    public Map<String, Object> simBatch(Map<String, Object> payload) {
        return postInternalRequired("/internal/v1/sim/batch", payload);
    }

    public Map<String, Object> getLinesStatusSafe() {
        try {
            Map<String, Object> res = restClient.get()
                    .uri("/internal/v1/lines/status")
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            if (res != null && res.get("lines") instanceof Map<?, ?> linesMap) {
                Map<String, Object> out = new LinkedHashMap<>();
                linesMap.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
        } catch (Exception e) {
            log.debug("voice-runtime lines status unavailable: {}", safeMsg(e));
        }
        return Map.of();
    }

    public Map<String, Object> restartLineSipSafe(Long lineId) {
        if (lineId == null) return Map.of("ok", false);
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/lines/{id}/restart", lineId)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", true);
        } catch (Exception e) {
            log.warn("voice-runtime line SIP restart failed for {}: {}", lineId, safeMsg(e));
            return Map.of("ok", false, "detail", safeMsg(e));
        }
    }

    public Map<String, Object> startLiveCallSafe(Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/calls/start")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("accepted", true);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            String detail = extractRuntimeDetail(e.getResponseBodyAsString());
            log.warn("voice-runtime live call start rejected (HTTP {}): {}", e.getStatusCode().value(), detail);
            return Map.of("accepted", false, "detail", detail.isEmpty() ? ("执行面拒绝呼叫 (HTTP " + e.getStatusCode().value() + ")") : detail);
        } catch (Exception e) {
            log.warn("voice-runtime live call start failed: {}", safeMsg(e));
            return Map.of("accepted", false, "detail", "语音执行面暂未连接");
        }
    }

    public void bindCallAliasSafe(String callUuid, String externalCallId) {
        if (callUuid == null || callUuid.isBlank() || externalCallId == null || externalCallId.isBlank()) return;
        try {
            restClient.post()
                    .uri("/internal/v1/calls/{callUuid}/alias", callUuid)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("externalCallId", externalCallId))
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("voice-runtime alias bind skipped for {}: {}", callUuid, safeMsg(e));
        }
    }

    public Map<String, Object> controlLiveCall(String callUuid, Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/calls/{callUuid}/control", callUuid)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of();
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code >= 400 && code < 500) {
                throw new com.aicall.common.BizException(code, "通话会话不存在或已结束");
            }
            throw new com.aicall.common.BizException(502, "语音执行面控制失败 (HTTP " + code + ")");
        } catch (Exception e) {
            log.warn("voice-runtime call control failed for {}: {}", callUuid, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未就绪");
        }
    }

    public byte[] fetchRecordingWav(String callUuid) {
        try {
            byte[] data = restClient.get()
                    .uri("/internal/v1/recordings/{callUuid}.wav", callUuid)
                    .retrieve()
                    .body(byte[].class);
            if (data == null || data.length < 44) {
                throw new com.aicall.common.BizException(404, "该通话录音尚未生成或已清理");
            }
            return data;
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code == 404) {
                throw new com.aicall.common.BizException(404, "该通话录音文件不存在");
            }
            throw new com.aicall.common.BizException(502, "拉取通话录音失败 (HTTP " + code + ")");
        } catch (com.aicall.common.BizException be) {
            throw be;
        } catch (Exception e) {
            log.warn("voice-runtime recording fetch failed for {}: {}", callUuid, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法播放录音");
        }
    }

    public AudioPayload fetchVoicePreviewAudio(Long voiceId, String voiceCode, String kind) {
        try {
            org.springframework.http.ResponseEntity<byte[]> resp = restClient.get()
                    .uri(uriBuilder -> {
                        var b = uriBuilder.path("/internal/v1/voices/{id}/preview.wav");
                        if (voiceCode != null && !voiceCode.isBlank()) {
                            b.queryParam("voiceCode", voiceCode.trim());
                        }
                        if (kind != null && !kind.isBlank()) {
                            b.queryParam("kind", kind.trim());
                        }
                        return b.build(voiceId);
                    })
                    .retrieve()
                    .toEntity(byte[].class);
            byte[] data = resp.getBody();
            if (data == null || data.length < 32) {
                throw new com.aicall.common.BizException(404, "音色试听音频不可用");
            }
            MediaType ct = resp.getHeaders().getContentType();
            String mime = ct != null ? ct.toString() : "audio/wav";
            return new AudioPayload(data, mime);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code == 404) {
                throw new com.aicall.common.BizException(404, "该音色尚未上传参考样本音频");
            }
            throw new com.aicall.common.BizException(502, "获取音色试听失败 (HTTP " + code + ")");
        } catch (com.aicall.common.BizException be) {
            throw be;
        } catch (Exception e) {
            log.warn("voice-runtime voice preview fetch failed for {}: {}", voiceId, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法试听音色");
        }
    }

    public byte[] fetchVoicePreviewWav(Long voiceId) {
        return fetchVoicePreviewAudio(voiceId, "", "auto").bytes();
    }

    public Map<String, Object> uploadVoiceReference(Long voiceId, Map<String, Object> payload) {
        try {
            Map<String, Object> res = mediaRestClient.post()
                    .uri("/internal/v1/voices/{id}/reference", voiceId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", true);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code >= 400 && code < 500) {
                String detail = extractRuntimeDetail(e.getResponseBodyAsString());
                throw new com.aicall.common.BizException(code, detail.isEmpty()
                        ? "克隆参考音频格式不支持、文件头损坏或超过 12MB 上限" : detail);
            }
            throw new com.aicall.common.BizException(502, "保存克隆参考音频失败 (HTTP " + code + ")");
        } catch (Exception e) {
            log.warn("voice-runtime uploadVoiceReference failed for {}: {}", voiceId, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法保存克隆参考音频");
        }
    }

    public void deleteVoiceAssetsSafe(Long voiceId) {
        if (voiceId == null) return;
        try {
            restClient.delete()
                    .uri("/internal/v1/voices/{id}", voiceId)
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.warn("voice-runtime deleteVoiceAssets failed for {} (disk files may remain): {}", voiceId, safeMsg(e));
        }
    }

    private boolean isTimeoutCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException) return true;
            cur = cur.getCause();
        }
        return false;
    }

    private String extractRuntimeDetail(String body) {
        if (body == null || body.isBlank()) return "";
        try {
            var node = JSON.readTree(body);
            if (node != null && node.has("detail") && !node.get("detail").isNull()) {
                var dNode = node.get("detail");
                String d = dNode.isTextual() ? dNode.asText("").trim() : dNode.toString().trim();
                return d.length() <= 240 ? d : d.substring(0, 240);
            }
        } catch (Exception ignored) {
            // Fallback to empty if body is non-JSON HTML/text
        }
        return "";
    }

    public record AudioPayload(byte[] bytes, String contentType) {}

    public Map<String, Object> listScriptAudio(Long scriptId) {
        try {
            Map<String, Object> res = restClient.get()
                    .uri("/internal/v1/script-audio/{scriptId}", scriptId)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("scriptId", scriptId, "items", Map.of());
        } catch (Exception e) {
            log.warn("voice-runtime listScriptAudio skipped for {}: {}", scriptId, safeMsg(e));
            return Map.of("scriptId", scriptId, "items", Map.of(), "offline", true);
        }
    }

    public AudioPayload fetchScriptAudio(Long scriptId, String itemKey) {
        try {
            org.springframework.http.ResponseEntity<byte[]> resp = restClient.get()
                    .uri("/internal/v1/script-audio/{scriptId}/{itemKey}", scriptId, itemKey)
                    .retrieve()
                    .toEntity(byte[].class);
            byte[] data = resp.getBody();
            if (data == null || data.length < 32) {
                throw new com.aicall.common.BizException(404, "该话术音频尚未生成或已删除");
            }
            MediaType ct = resp.getHeaders().getContentType();
            String mime = ct != null ? ct.toString() : "audio/wav";
            return new AudioPayload(data, mime);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code == 404) {
                throw new com.aicall.common.BizException(404, "暂无音频文件，请先录音、合成或克隆");
            }
            throw new com.aicall.common.BizException(502, "获取话术音频失败 (HTTP " + code + ")");
        } catch (com.aicall.common.BizException be) {
            throw be;
        } catch (Exception e) {
            log.warn("voice-runtime fetchScriptAudio failed ({}/{}): {}", scriptId, itemKey, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法播放音频");
        }
    }

    public Map<String, Object> synthesizeScriptAudio(Long scriptId, String itemKey, Map<String, Object> payload) {
        try {
            Map<String, Object> res = mediaRestClient.post()
                    .uri("/internal/v1/script-audio/{scriptId}/{itemKey}/synthesize", scriptId, itemKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", true);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            String detail = extractRuntimeDetail(e.getResponseBodyAsString());
            if (code >= 400 && code < 500) {
                throw new com.aicall.common.BizException(code, detail.isEmpty()
                        ? "语音合成参数无效（请检查话术文本是否为空）" : detail);
            }
            throw new com.aicall.common.BizException(502, detail.isEmpty()
                    ? "语音合成失败 (HTTP " + code + ")" : detail);
        } catch (Exception e) {
            log.warn("voice-runtime synthesizeScriptAudio failed ({}/{}): {}", scriptId, itemKey, safeMsg(e));
            if (isTimeoutCause(e)) {
                throw new com.aicall.common.BizException(504, "语音克隆合成超时，请检查本地 Breeze 或云端 TTS 响应速度");
            }
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法合成音频");
        }
    }

    public Map<String, Object> uploadScriptAudio(Long scriptId, String itemKey, Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri("/internal/v1/script-audio/{scriptId}/{itemKey}/upload", scriptId, itemKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", true);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code >= 400 && code < 500) {
                throw new com.aicall.common.BizException(code, "音频格式不支持或文件超过 8MB 上限");
            }
            throw new com.aicall.common.BizException(502, "保存录音文件失败 (HTTP " + code + ")");
        } catch (Exception e) {
            log.warn("voice-runtime uploadScriptAudio failed ({}/{}): {}", scriptId, itemKey, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法上传录音");
        }
    }

    public Map<String, Object> deleteScriptAudio(Long scriptId, String itemKey) {
        try {
            Map<String, Object> res = restClient.delete()
                    .uri("/internal/v1/script-audio/{scriptId}/{itemKey}", scriptId, itemKey)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of("ok", true, "deleted", true);
        } catch (org.springframework.web.client.RestClientResponseException e) {
            throw new com.aicall.common.BizException(502, "删除音频文件失败 (HTTP " + e.getStatusCode().value() + ")");
        } catch (Exception e) {
            log.warn("voice-runtime deleteScriptAudio failed ({}/{}): {}", scriptId, itemKey, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面暂未连接，无法删除音频");
        }
    }

    private Map<String, Object> postInternalRequired(String uri, Map<String, Object> payload) {
        try {
            Map<String, Object> res = restClient.post()
                    .uri(uri)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
            return res != null ? res : Map.of();
        } catch (org.springframework.web.client.RestClientResponseException e) {
            int code = e.getStatusCode().value();
            if (code >= 400 && code < 500) {
                throw new com.aicall.common.BizException(code, "仿真请求参数或会话无效");
            }
            log.warn("voice-runtime error on {}: HTTP {}", uri, code);
            throw new com.aicall.common.BizException(502, "语音执行面处理失败 (HTTP " + code + ")");
        } catch (Exception e) {
            log.warn("voice-runtime unreachable on {}: {}", uri, safeMsg(e));
            throw new com.aicall.common.BizException(502, "语音执行面(voice-runtime) 暂未就绪，请稍后重试");
        }
    }

    private String safeMsg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }
}
