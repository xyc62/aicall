package com.aicall.bridge;

import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.CallBlacklist;
import com.aicall.module.admin.entity.ShieldRule;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.CallBlacklistMapper;
import com.aicall.module.admin.mapper.ShieldRuleMapper;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.module.bot.service.BotScriptService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class InfraSyncService {
    private final AtomicLong infraVersion = new AtomicLong(1);
    private final SipLineMapper lineMapper;
    private final ShieldRuleMapper shieldMapper;
    private final CallBlacklistMapper blacklistMapper;
    private final SystemConfigService configService;
    private final BotScriptService botScriptService;
    private final SecretCryptoService crypto;
    private final VoiceRuntimeClient runtimeClient;
    private final ObjectMapper objectMapper;

    public InfraSyncService(
            SipLineMapper lineMapper,
            ShieldRuleMapper shieldMapper,
            CallBlacklistMapper blacklistMapper,
            SystemConfigService configService,
            BotScriptService botScriptService,
            SecretCryptoService crypto,
            VoiceRuntimeClient runtimeClient,
            ObjectMapper objectMapper
    ) {
        this.lineMapper = lineMapper;
        this.shieldMapper = shieldMapper;
        this.blacklistMapper = blacklistMapper;
        this.configService = configService;
        this.botScriptService = botScriptService;
        this.crypto = crypto;
        this.runtimeClient = runtimeClient;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> buildBootstrapPayload() {
        Map<String, Object> payload = buildSnapshot(infraVersion.get());
        payload.put("bootstrappedAt", LocalDateTime.now().toString());
        return payload;
    }

    public Map<String, Object> syncAll() {
        long ver = infraVersion.incrementAndGet();
        return runtimeClient.reloadInfraSafe(buildSnapshot(ver));
    }

    private Map<String, Object> buildSnapshot(long ver) {
        List<Map<String, Object>> lines = lineMapper.selectList(
                new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId))
                .stream().map(this::toRuntimeLine).toList();

        List<Map<String, Object>> shieldRules = shieldMapper.selectList(
                new LambdaQueryWrapper<ShieldRule>().orderByAsc(ShieldRule::getId))
                .stream().map(this::toRuntimeShield).toList();

        LocalDateTime now = LocalDateTime.now();
        List<String> activeBlacklist = blacklistMapper.selectList(null).stream()
                .filter(b -> b.getExpireAt() == null || b.getExpireAt().isAfter(now))
                .map(CallBlacklist::getPhone)
                .distinct()
                .toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("infraVersion", ver);
        payload.put("configs", configService.getAllDecryptedForRuntime());
        payload.put("lines", lines);
        payload.put("shieldRules", shieldRules);
        payload.put("blacklistPhones", activeBlacklist);
        payload.put("compiledScripts", botScriptService.buildAllCompiledScriptsForRuntime(1L));
        return payload;
    }

    public Map<String, Object> toRuntimeLine(SipLine l) {
        Map<String, Object> extra = parseLineExtra(l.getExtraJson());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", l.getId());
        m.put("name", l.getName());
        m.put("enabled", l.getEnabled() != null && l.getEnabled() == 1);
        m.put("mediaTransport", l.getMediaTransport());
        m.put("dialMode", (l.getDialMode() == null || l.getDialMode().isBlank()) ? "sim" : l.getDialMode());
        m.put("sipServer", l.getSipServer());
        m.put("sipPort", l.getSipPort());
        m.put("username", l.getUsername());
        m.put("password", crypto.decrypt(l.getPasswordEnc()));
        m.put("ownerUserId", l.getOwnerUserId());
        m.put("scriptId", l.getScriptId());
        m.put("voiceCode", l.getVoiceCode());
        m.put("concurrencyLimit", l.getConcurrencyLimit());
        m.put("wsExt", l.getWsExt());
        m.put("ctiSeatNumber", String.valueOf(extra.getOrDefault("ctiSeatNumber", "")));
        m.put("ctiDialPath", String.valueOf(extra.getOrDefault("ctiDialPath", "")));
        return m;
    }

    public Map<String, Object> parseLineExtra(String extraJson) {
        if (extraJson == null || extraJson.isBlank()) return Map.of();
        try {
            return objectMapper.readValue(extraJson, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private Map<String, Object> toRuntimeShield(ShieldRule r) {
        List<String> words;
        try {
            words = objectMapper.readValue(r.getWordsJson() == null ? "[]" : r.getWordsJson(), new TypeReference<>() {});
        } catch (Exception e) {
            words = List.of();
        }
        boolean isCustom = "custom_words".equals(r.getRuleType());
        boolean flag = r.getEnabled() != null && r.getEnabled() == 1;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("tenantId", r.getTenantId() == null ? 1L : r.getTenantId());
        m.put("ruleType", r.getRuleType());
        m.put("code", r.getCode());
        m.put("name", r.getName());
        // custom_words always intercepts; its enabled column stores autoBlacklistEnabled
        m.put("enabled", isCustom ? true : flag);
        m.put("autoBlacklistEnabled", isCustom ? flag : (r.getJoinGlobalPool() != null && r.getJoinGlobalPool() == 1));
        m.put("joinGlobalPool", r.getJoinGlobalPool() != null && r.getJoinGlobalPool() == 1);
        m.put("matchValidDays", r.getMatchValidDays() == null ? 30 : r.getMatchValidDays());
        m.put("words", words);
        return m;
    }
}
