package com.aicall;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.common.SecretCryptoService;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.module.inbound.service.InboundService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_chitu_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class ChituCtiBridgeTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ChituCtiClient chituCtiClient;

    @Autowired
    private SecretCryptoService crypto;

    @Autowired
    private InboundService inboundService;

    @Autowired
    private LiveCallService liveCallService;

    private Cookie loginAsAdmin() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123456\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return r.getResponse().getCookie("AICALL_SESSION");
    }

    @Test
    void chituCtiCryptoSignAndSsrfValidation() {
        String secret = "chitu-test-secret-0123456789";
        byte[] fixedIv = "0123456789abcdef".getBytes(StandardCharsets.UTF_8);
        String payload = "{\"extension\":\"10004_1001\",\"callee\":\"13800138000\"}";

        String cipher = chituCtiClient.encryptBody(secret, payload, fixedIv);
        assertThat(cipher).isNotBlank();
        assertThat(chituCtiClient.decryptBody(secret, cipher)).isEqualTo(payload);

        String sig1 = chituCtiClient.signRequest(secret, "1700000000", "nonce123", cipher, "/open/cti/dial");
        String sig2 = chituCtiClient.signRequest(secret, "1700000000", "nonce123", cipher, "/open/cti/dial");
        assertThat(sig1).hasSize(64).isEqualTo(sig2);

        assertThat(ChituCtiClient.validateSafeHttpUrl("http://169.254.169.254/latest")).isNotNull();
        assertThat(ChituCtiClient.validateSafeHttpUrl("https://metadata.google.internal")).isNotNull();
        assertThat(ChituCtiClient.validateSafeHttpUrl("ws://crm.example.com")).isNotNull();
        assertThat(ChituCtiClient.validateSafeHttpUrl("https://crm.example.com")).isNull();

        assertThat(crypto.isSecretField("aliyunAccessKeyId")).isTrue();
        assertThat(crypto.isSecretField("aliyunAccessKeySecret")).isTrue();
        assertThat(crypto.isSecretField("tencentAppId")).isFalse();
    }

    @Test
    void adminEngineNewFieldsMaskingAndCtiProbeAndRealLineCrud() throws Exception {
        Cookie admin = loginAsAdmin();

        // 1. Update ASR with Aliyun AK/SK + Tencent AppId -> AK/SK returned masked, AppId returned plain
        MvcResult asrRes = mockMvc.perform(put("/api/v1/admin/configs/asr")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "provider", "aliyun",
                                "aliyunAppKey", "ak-app-01",
                                "aliyunAccessKeyId", "LTAI5tRealKeyId",
                                "aliyunAccessKeySecret", "RealSecretValue999",
                                "tencentAppId", "1300000099"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode asrVals = objectMapper.readTree(asrRes.getResponse().getContentAsString()).path("data").path("values");
        assertThat(asrVals.path("aliyunAccessKeyId").asText()).isEqualTo(SecretCryptoService.MASK);
        assertThat(asrVals.path("aliyunAccessKeySecret").asText()).isEqualTo(SecretCryptoService.MASK);
        assertThat(asrVals.path("tencentAppId").asText()).isEqualTo("1300000099");

        // 2. Probe CTI config endpoint
        MvcResult ctiProbe = mockMvc.perform(post("/api/v1/admin/health/cti")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "baseUrl", "https://crm.example.com",
                                "apiKey", "cti-key-1",
                                "apiSecret", "cti-secret-1",
                                "dialPath", "/open/cti/dial"
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(ctiProbe.getResponse().getContentAsString()).path("data").path("ok").asBoolean()).isTrue();

        // 3. Create Chitu WS real line (auto-sets mediaTransport=ws)
        MvcResult createLine = mockMvc.perform(post("/api/v1/admin/lines")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "赤兔实线测试-01",
                                "dialMode", "chitu_ws",
                                "mediaTransport", "rtp",
                                "username", "10004_8801",
                                "wsExt", "10004_8801",
                                "ctiSeatNumber", "10004_6001",
                                "ctiDialPath", "/open/cti/callout",
                                "concurrencyLimit", 3
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode lineData = objectMapper.readTree(createLine.getResponse().getContentAsString()).path("data");
        long lineId = lineData.path("id").asLong();
        assertThat(lineData.path("dialMode").asText()).isEqualTo("chitu_ws");
        assertThat(lineData.path("mediaTransport").asText()).isEqualTo("ws");
        assertThat(lineData.path("ctiSeatNumber").asText()).isEqualTo("10004_6001");
        assertThat(lineData.path("ctiDialPath").asText()).isEqualTo("/open/cti/callout");

        // Cleanup created test line
        mockMvc.perform(delete("/api/v1/admin/lines/" + lineId).cookie(admin))
                .andExpect(status().isOk());

        // 4. Reject unsafe ctiDialPath (path traversal)
        mockMvc.perform(post("/api/v1/admin/lines")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "非法路径测试",
                                "dialMode", "chitu_ws",
                                "username", "10004_9999",
                                "wsExt", "10004_9999",
                                "ctiDialPath", "/open/cti/../../admin"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        // 5. Real inbound WS match via InboundService + externalCallId idempotency
        Map<String, Object> inb1 = inboundService.acceptRealInboundWs("chitu-inb-9001", "8001", "13900139001");
        assertThat(inb1.get("accepted")).isEqualTo(true);
        assertThat(String.valueOf(inb1.get("callUuid"))).startsWith("inb-");

        Map<String, Object> inb2 = inboundService.acceptRealInboundWs("chitu-inb-9001", "8001", "13900139001");
        assertThat(inb2.get("accepted")).isEqualTo(true);
        assertThat(inb2.get("reused")).isEqualTo(true);
        assertThat(inb2.get("callUuid")).isEqualTo(inb1.get("callUuid"));
    }

    @Test
    void chituOutboundFallbackMatchesByExtAndPeerWithoutClobberingCrmCallId() throws Exception {
        Cookie admin = loginAsAdmin();

        // Cross-tenant ext matching must NOT cross-match different tenant prefixes
        assertThat(LiveCallService.extMatches("10004_7701", "7701")).isTrue();
        assertThat(LiveCallService.extMatches("7701", "10004_7701")).isTrue();
        assertThat(LiveCallService.extMatches("10004_7701", "10005_7701")).isFalse();

        // Landline area-code, +86 prefix, SIP URI, and extension suffix phone matching
        assertThat(LiveCallService.phoneMatches("010-88881234", "+861088881234")).isTrue();
        assertThat(LiveCallService.phoneMatches("010-88881234", "88881234")).isTrue();
        assertThat(LiveCallService.phoneMatches("13800138999", "sip:+8613800138999@10.0.0.1:5060")).isTrue();
        assertThat(LiveCallService.phoneMatches("010-88881234#102", "01088881234")).isTrue();
        assertThat(LiveCallService.phoneMatches("13800138999", "13800138998")).isFalse();

        MvcResult createLine = mockMvc.perform(post("/api/v1/admin/lines")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "赤兔外呼兜底匹配测试线",
                                "dialMode", "chitu_ws",
                                "mediaTransport", "ws",
                                "username", "10004_7701",
                                "wsExt", "10004_7701",
                                "concurrencyLimit", 5
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        long lineId = objectMapper.readTree(createLine.getResponse().getContentAsString()).path("data").path("id").asLong();

        try {
            DialTask task = new DialTask();
            task.setId(991L);
            task.setName("实线外呼测试任务");
            task.setLineId(lineId);
            task.setScriptId(1L);

            DialLead lead = new DialLead();
            lead.setPhone("13800138999");
            lead.setCustomerName("孙女士");

            String outboundUuid = "call-out-fallback-01";
            LiveCallService.LiveCallState st = liveCallService.registerDialingCall(
                    1L, 1L, task, lead, "测试话术", outboundUuid, "outbound", "chitu_ws", "crm-dial-001"
            );

            // Chitu audiows connects with FreeSWITCH call_uuid ("fs-uuid-8888"), bare ext "7701", and "+86" prefixed peer
            Map<String, Object> matched = inboundService.acceptRealInboundWs("fs-uuid-8888", "7701", "+8613800138999");
            assertThat(matched.get("accepted")).isEqualTo(true);
            assertThat(matched.get("reused")).isEqualTo(true);
            assertThat(matched.get("matchedOutbound")).isEqualTo(true);
            assertThat(matched.get("callUuid")).isEqualTo(outboundUuid);

            // Both CRM callId and FreeSWITCH call_uuid resolve to the same call, and authoritative FreeSWITCH meta.call_id becomes primary externalCallId
            assertThat(liveCallService.findActiveByExternalCallId("fs-uuid-8888")).isNotNull();
            assertThat(liveCallService.findActiveByExternalCallId("crm-dial-001")).isNotNull();
            assertThat(st.externalCallId).isEqualTo("fs-uuid-8888");
            // Anti-hijack: once mediaAttached=true, a second distinct FS UUID must NOT hijack this ringing outbound call
            assertThat(liveCallService.findRingingOutboundByExtAndPeer(1L, "7701", "13800138999")).isNull();

            liveCallService.abortFailedDial(st, "测试结束清理");
            assertThat(liveCallService.findActiveByExternalCallId("fs-uuid-8888")).isNull();
            assertThat(liveCallService.findActiveByExternalCallId("crm-dial-001")).isNull();
        } finally {
            mockMvc.perform(delete("/api/v1/admin/lines/" + lineId).cookie(admin))
                    .andExpect(status().isOk());
        }
    }
}
