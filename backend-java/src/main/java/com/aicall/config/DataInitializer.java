package com.aicall.config;

import com.aicall.bridge.InfraSyncService;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.admin.entity.CallBlacklist;
import com.aicall.module.admin.entity.ShieldRule;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.entity.VoiceProfile;
import com.aicall.module.admin.mapper.CallBlacklistMapper;
import com.aicall.module.admin.mapper.ShieldRuleMapper;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.mapper.VoiceProfileMapper;
import com.aicall.module.admin.service.DialogueKeywordService;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.module.bot.service.BotSeedHelper;
import com.aicall.module.crm.service.CrmAndInboundSeedHelper;
import com.aicall.module.dial.service.DialSeedHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class DataInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(DataInitializer.class);

    private final Environment env;
    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final VoiceProfileMapper voiceMapper;
    private final ShieldRuleMapper shieldMapper;
    private final CallBlacklistMapper blacklistMapper;
    private final SystemConfigService configService;
    private final DialogueKeywordService dialogueKeywordService;
    private final BotSeedHelper botSeedHelper;
    private final DialSeedHelper dialSeedHelper;
    private final CrmAndInboundSeedHelper crmAndInboundSeedHelper;
    private final InfraSyncService infraSyncService;
    private final PasswordEncoder passwordEncoder;
    private final SecretCryptoService crypto;
    private final String sessionSecret;
    private final String masterKey;
    private final String internalToken;
    private final String initAdminPwd;

    public DataInitializer(
            Environment env,
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            VoiceProfileMapper voiceMapper,
            ShieldRuleMapper shieldMapper,
            CallBlacklistMapper blacklistMapper,
            SystemConfigService configService,
            DialogueKeywordService dialogueKeywordService,
            BotSeedHelper botSeedHelper,
            DialSeedHelper dialSeedHelper,
            CrmAndInboundSeedHelper crmAndInboundSeedHelper,
            InfraSyncService infraSyncService,
            PasswordEncoder passwordEncoder,
            SecretCryptoService crypto,
            @Value("${aicall.security.session-secret}") String sessionSecret,
            @Value("${aicall.security.master-key}") String masterKey,
            @Value("${aicall.security.internal-token}") String internalToken,
            @Value("${aicall.security.init-admin-password:admin123456}") String initAdminPwd
    ) {
        this.env = env;
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.voiceMapper = voiceMapper;
        this.shieldMapper = shieldMapper;
        this.blacklistMapper = blacklistMapper;
        this.configService = configService;
        this.dialogueKeywordService = dialogueKeywordService;
        this.botSeedHelper = botSeedHelper;
        this.dialSeedHelper = dialSeedHelper;
        this.crmAndInboundSeedHelper = crmAndInboundSeedHelper;
        this.infraSyncService = infraSyncService;
        this.passwordEncoder = passwordEncoder;
        this.crypto = crypto;
        this.sessionSecret = sessionSecret;
        this.masterKey = masterKey;
        this.internalToken = internalToken;
        this.initAdminPwd = initAdminPwd;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean isProd = Arrays.asList(env.getActiveProfiles()).contains("prod");
        if (isProd) {
            validateProdSecret("AICALL_SESSION_SECRET", sessionSecret);
            validateProdSecret("AICALL_MASTER_KEY", masterKey);
            validateProdSecret("AICALL_INTERNAL_TOKEN", internalToken);
        }

        // Only bootstrap initial accounts when sys_user table is completely empty (never resurrect deleted users!)
        SysUser emp = null;
        if (userMapper.selectCount(null) == 0) {
            createUser("admin", "系统管理员", "SUPER_ADMIN", initAdminPwd, "", "", false, "[]");
            if (!isProd) {
                emp = createUser("zhangsan", "张顾问", "EMPLOYEE", "123456", "10004_1001", "13800138001", true, "[\"A\",\"B\"]");
            }
            log.info("Bootstrapped initial system accounts (prod={})", isProd);
        }

        seedConfigs();
        seedShieldRules();
        if (!isProd) {
            seedLines(emp != null ? emp.getId() : null);
            seedVoices();
            seedBlacklist();
            botSeedHelper.seedIfEmpty();
            dialSeedHelper.seedIfEmpty();
            crmAndInboundSeedHelper.seedIfEmpty();
        }
        // Push seeded lines, configs, shield rules & compiled scripts to voice-runtime
        infraSyncService.syncAll();
    }

    private void validateProdSecret(String name, String value) {
        if (value == null || value.length() < 32 || value.toLowerCase().contains("dev") || value.toLowerCase().contains("placeholder")) {
            throw new IllegalStateException("生产环境禁止使用默认或弱密钥，请配置 >=32 字节的环境变量: " + name);
        }
    }

    private SysUser createUser(String username, String displayName, String role, String rawPwd,
                               String seat, String mobile, boolean push, String levels) {
        SysUser u = new SysUser();
        u.setTenantId(1L);
        u.setUsername(username);
        u.setDisplayName(displayName);
        u.setRole(role);
        u.setPasswordHash(passwordEncoder.encode(rawPwd));
        u.setEnabled(1);
        u.setTokenVersion(1);
        u.setSeatNumber(seat);
        u.setMobile(mobile);
        u.setPushEnabled(push ? 1 : 0);
        u.setPushLevels(levels);
        u.setCreatedAt(LocalDateTime.now());
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.insert(u);
        return u;
    }

    private void seedConfigs() {
        configService.seedIfAbsent("asr", mapOf(
                "provider", "aliyun",
                "sampleRate", 8000,
                "aliyunNlsUrl", "wss://nls-gateway-cn-shanghai.aliyuncs.com/ws/v1",
                "aliyunAppKey", "",
                "aliyunNlsToken", "",
                "aliyunAccessKeyId", "",
                "aliyunAccessKeySecret", "",
                "tencentAppId", "",
                "tencentSecretId", "",
                "tencentSecretKey", "",
                "tencentEngine", "8k_zh_large",
                "hotwords", "",
                "sensevoiceUrl", "http://127.0.0.1:8200",
                "fireredUrl", "",
                "vadEnergyThreshold", 420,
                "vadSilenceMs", 800,
                "vadAdaptiveEnabled", true
        ));
        configService.seedIfAbsent("tts", mapOf(
                "provider", "aliyun",
                "defaultVoice", "xiaoyun",
                "speed", 1.0,
                "cloneEngine", "qianwen",
                "qianwenBaseUrl", "https://dashscope.aliyuncs.com/api/v1",
                "qianwenModel", "cosyvoice-v2",
                "qianwenApiKey", "",
                "breezeUrl", "http://127.0.0.1:8300",
                "cloneFallbackVoice", "xiaoyun",
                "presetAudioEnabled", true
        ));
        configService.seedIfAbsent("llm", mapOf(
                "enabled", true,
                "baseUrl", "https://api.deepseek.com/v1",
                "apiKey", "",
                "model", "deepseek-chat",
                "routerModel", "deepseek-chat",
                "disableThinking", true,
                "firstSentenceTimeoutSec", 2.5,
                "totalTimeoutSec", 8.0
        ));
        configService.seedIfAbsent("bge", mapOf(
                "enabled", false,
                "url", "http://127.0.0.1:8100",
                "apiKey", "",
                "directThreshold", 0.82,
                "llmThreshold", 0.62,
                "margin", 0.06
        ));
        configService.seedIfAbsent("cti", mapOf(
                "enabled", false,
                "baseUrl", "",
                "apiKey", "",
                "apiSecret", "",
                "dialPath", "/open/cti/dial",
                "transferPath", "/open/cti/transfer",
                "markPath", "/open/cti/mark",
                "timeoutSec", 8,
                "defaultTransferTarget", "",
                "hangupAfterTransfer", true,
                "hangupDelaySec", 2,
                "recordQueryBaseUrl", "",
                "recordAudioBaseUrl", ""
        ));
        configService.seedIfAbsent("webhook", mapOf(
                "enabled", false,
                "webhookUrl", "",
                "webhookUrl2", "",
                "authToken", "",
                "notifyPartials", false
        ));
        configService.seedIfAbsent("mcp", mapOf(
                "enabled", false,
                "host", "127.0.0.1",
                "port", 8765,
                "authToken", ""
        ));
        configService.seedIfAbsent("sip", mapOf(
                "serverHost", "192.168.1.100",
                "serverPort", 5060,
                "transport", "udp",
                "codec", "pcmu",
                "rtpPortStart", 20000,
                "rtpPortEnd", 20200,
                "autoAdvertise", true,
                "advertiseHost", ""
        ));
        dialogueKeywordService.seedIfAbsent();
    }

    private void seedLines(Long empId) {
        if (lineMapper.selectCount(null) > 0) return;
        SipLine line1 = new SipLine();
        line1.setTenantId(1L);
        line1.setName("华东外呼主线-01");
        line1.setEnabled(1);
        line1.setMediaTransport("rtp");
        line1.setSipServer("192.168.1.100");
        line1.setSipPort(5060);
        line1.setUsername("8001");
        line1.setPasswordEnc(crypto.encrypt("sip-demo-8001"));
        line1.setOwnerUserId(empId);
        line1.setScriptId(101L);
        line1.setVoiceCode("xiaoyun");
        line1.setConcurrencyLimit(4);
        line1.setWsExt("");
        line1.setCreatedAt(LocalDateTime.now());
        line1.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(line1);

        SipLine line2 = new SipLine();
        line2.setTenantId(1L);
        line2.setName("赤兔WS媒体线-02");
        line2.setEnabled(1);
        line2.setMediaTransport("ws");
        line2.setSipServer("");
        line2.setSipPort(5060);
        line2.setUsername("10004_1001");
        line2.setPasswordEnc("");
        line2.setOwnerUserId(empId);
        line2.setScriptId(101L);
        line2.setVoiceCode("clone:zhangsan:v1");
        line2.setConcurrencyLimit(8);
        line2.setWsExt("10004_1001");
        line2.setCreatedAt(LocalDateTime.now());
        line2.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(line2);
    }

    private void seedVoices() {
        if (voiceMapper.selectCount(null) > 0) return;
        VoiceProfile v1 = new VoiceProfile();
        v1.setTenantId(1L);
        v1.setUsername("zhangsan");
        v1.setDisplayName("张顾问");
        v1.setVersionNo(1);
        v1.setStatus("approved");
        v1.setSource("upload");
        v1.setProviderEngine("qianwen");
        v1.setProviderVoiceId("cosyvoice-zhangsan-v1");
        v1.setProviderStatus("ready");
        v1.setSpeechSeconds(24.6);
        v1.setRefAudioPath("");
        v1.setPregenTotal(42);
        v1.setPregenDone(42);
        v1.setPregenRunning(0);
        v1.setNote("标准清晰度，通过审核");
        v1.setCreatedAt(LocalDateTime.now().minusDays(2));
        v1.setUpdatedAt(LocalDateTime.now().minusDays(1));
        voiceMapper.insert(v1);

        VoiceProfile v2 = new VoiceProfile();
        v2.setTenantId(1L);
        v2.setUsername("zhangsan");
        v2.setDisplayName("张顾问");
        v2.setVersionNo(2);
        v2.setStatus("pending");
        v2.setSource("upload");
        v2.setProviderEngine("qianwen");
        v2.setProviderVoiceId("cosyvoice-zhangsan-v2");
        v2.setProviderStatus("ready");
        v2.setSpeechSeconds(31.2);
        v2.setRefAudioPath("");
        v2.setPregenTotal(42);
        v2.setPregenDone(0);
        v2.setPregenRunning(0);
        v2.setNote("新录降噪版本，待管理员审核");
        v2.setCreatedAt(LocalDateTime.now().minusHours(3));
        v2.setUpdatedAt(LocalDateTime.now().minusHours(3));
        voiceMapper.insert(v2);
    }

    private void seedShieldRules() {
        if (shieldMapper.selectCount(null) > 0) {
            // Backfill common hostile words onto untouched initial dev seed row
            ShieldRule cr = shieldMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ShieldRule>()
                    .eq(ShieldRule::getCode, "complaint_risk"));
            if (cr != null && "[\"投诉你们\",\"工信部\",\"12315\",\"骚扰电话\",\"报警\",\"黑名单\",\"再打就举报\",\"拉黑\"]".equals(cr.getWordsJson())) {
                cr.setWordsJson("[\"滚\",\"滚蛋\",\"骗子\",\"神经病\",\"投诉你们\",\"工信部\",\"12315\",\"骚扰电话\",\"报警\",\"黑名单\",\"再打就举报\",\"拉黑\"]");
                cr.setUpdatedAt(LocalDateTime.now());
                shieldMapper.updateById(cr);
            }
            return;
        }
        insertShield("system_cat", "ai_assistant", "运营商留言 / AI 助理",
                "识别小度、和留言、电信天翼助理等非真人应答并秒挂", true, true, 30,
                "[\"智能助理\",\"语音信箱\",\"请留言\",\"嘀声后留言\",\"我现在不方便接听\",\"帮您转达\",\"和留言\",\"天翼助理\"]");
        insertShield("system_cat", "complaint_risk", "投诉 / 敏感预警词",
                "命中辱骂、强投诉或监管举报意向词时立刻礼貌挂断并加黑", true, true, 90,
                "[\"滚\",\"滚蛋\",\"骗子\",\"神经病\",\"投诉你们\",\"工信部\",\"12315\",\"骚扰电话\",\"报警\",\"黑名单\",\"再打就举报\",\"拉黑\"]");
        insertShield("system_cat", "carrier_invalid", "空号 / 停机 / 关机提示",
                "拦截运营商系统提示音，避免消耗多轮大模型与 TTS", true, false, 15,
                "[\"您拨打的电话已关机\",\"暂时无法接通\",\"已停机\",\"是空号\",\"呼叫转移\",\"正在通话中\"]");
        insertShield("custom_words", "tenant_custom", "专属拦截词库",
                "本账号自定义拦截关键词", true, false, 30,
                "[\"同行调研\",\"中介推销\",\"已经办理过了\"]");
    }

    private void insertShield(String type, String code, String name, String summary,
                              boolean enabled, boolean globalPool, int validDays, String wordsJson) {
        ShieldRule r = new ShieldRule();
        r.setTenantId(1L);
        r.setRuleType(type);
        r.setCode(code);
        r.setName(name);
        r.setSummary(summary);
        r.setEnabled(enabled ? 1 : 0);
        r.setJoinGlobalPool(globalPool ? 1 : 0);
        r.setMatchValidDays(validDays);
        r.setWordsJson(wordsJson);
        r.setUpdatedAt(LocalDateTime.now());
        shieldMapper.insert(r);
    }

    private void seedBlacklist() {
        if (blacklistMapper.selectCount(null) > 0) return;
        CallBlacklist b1 = new CallBlacklist();
        b1.setTenantId(1L);
        b1.setPhone("13900139000");
        b1.setSource("shield");
        b1.setIsGlobal(1);
        b1.setReason("命中天盾词库：投诉 / 敏感预警词");
        b1.setExpireAt(LocalDateTime.now().plusDays(90));
        b1.setCreatedAt(LocalDateTime.now().minusDays(1));
        blacklistMapper.insert(b1);

        CallBlacklist b2 = new CallBlacklist();
        b2.setTenantId(1L);
        b2.setPhone("13700137008");
        b2.setSource("manual");
        b2.setIsGlobal(0);
        b2.setReason("客户要求不再致电");
        b2.setExpireAt(null);
        b2.setCreatedAt(LocalDateTime.now().minusHours(5));
        blacklistMapper.insert(b2);
    }

    private Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
