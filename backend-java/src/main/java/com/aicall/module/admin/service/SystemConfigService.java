package com.aicall.module.admin.service;

import com.aicall.common.BizException;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.SysConfig;
import com.aicall.module.admin.mapper.SysConfigMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

@Service
public class SystemConfigService {
    public static final Set<String> VALID_SECTIONS = Set.of(
            "asr", "tts", "llm", "bge", "cti", "webhook", "mcp", "sip", DialogueKeywordService.SECTION
    );

    private final SysConfigMapper configMapper;
    private final SecretCryptoService crypto;
    private final ObjectMapper objectMapper;

    public SystemConfigService(SysConfigMapper configMapper, SecretCryptoService crypto, ObjectMapper objectMapper) {
        this.configMapper = configMapper;
        this.crypto = crypto;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> getMaskedSection(String section) {
        validateSection(section);
        SysConfig row = findRow(section);
        Map<String, Object> stored = parseMap(row == null ? "{}" : row.getPayloadJson());
        List<String> configured = new ArrayList<>();
        Map<String, Object> masked = crypto.maskForDisplay(stored, configured);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("section", section);
        result.put("values", masked);
        result.put("configuredSecrets", configured);
        result.put("updatedBy", row == null ? "" : row.getUpdatedBy());
        result.put("updatedAt", row == null ? null : row.getUpdatedAt());
        return result;
    }

    public Map<String, Object> getAllMaskedSections() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String sec : List.of("asr", "tts", "llm", "bge", "cti", "webhook", "mcp", "sip")) {
            out.put(sec, getMaskedSection(sec));
        }
        return out;
    }

    public Map<String, Object> updateSection(String section, Map<String, Object> incoming, String operator) {
        validateSection(section);
        SysConfig row = findRow(section);
        Map<String, Object> existing = parseMap(row == null ? "{}" : row.getPayloadJson());
        Map<String, Object> merged = crypto.mergeAndEncrypt(existing, incoming);
        String json = toJson(merged);
        if (row == null) {
            row = new SysConfig();
            row.setTenantId(1L);
            row.setSection(section);
            row.setPayloadJson(json);
            row.setUpdatedBy(operator);
            row.setUpdatedAt(LocalDateTime.now());
            configMapper.insert(row);
        } else {
            row.setPayloadJson(json);
            row.setUpdatedBy(operator);
            row.setUpdatedAt(LocalDateTime.now());
            configMapper.updateById(row);
        }
        return getMaskedSection(section);
    }

    /**
     * Strictly for internal voice-runtime bootstrap/reload over authenticated channel.
     */
    public Map<String, Map<String, Object>> getAllDecryptedForRuntime() {
        Map<String, Map<String, Object>> all = new LinkedHashMap<>();
        for (String sec : VALID_SECTIONS) {
            SysConfig row = findRow(sec);
            Map<String, Object> stored = parseMap(row == null ? "{}" : row.getPayloadJson());
            all.put(sec, crypto.decryptForRuntime(stored));
        }
        return all;
    }

    public Map<String, Object> getDecryptedSection(String section) {
        validateSection(section);
        SysConfig row = findRow(section);
        return crypto.decryptForRuntime(parseMap(row == null ? "{}" : row.getPayloadJson()));
    }

    public void seedIfAbsent(String section, Map<String, Object> defaults) {
        if (findRow(section) != null) return;
        SysConfig row = new SysConfig();
        row.setTenantId(1L);
        row.setSection(section);
        row.setPayloadJson(toJson(crypto.mergeAndEncrypt(Collections.emptyMap(), defaults)));
        row.setUpdatedBy("seed");
        row.setUpdatedAt(LocalDateTime.now());
        configMapper.insert(row);
    }

    private SysConfig findRow(String section) {
        return configMapper.selectOne(new LambdaQueryWrapper<SysConfig>()
                .eq(SysConfig::getTenantId, 1L)
                .eq(SysConfig::getSection, section));
    }

    private void validateSection(String section) {
        if (section == null || !VALID_SECTIONS.contains(section)) {
            throw new BizException(422, "不支持的配置分节: " + section);
        }
    }

    private Map<String, Object> parseMap(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            throw new IllegalStateException("Serialize config failed", e);
        }
    }
}
