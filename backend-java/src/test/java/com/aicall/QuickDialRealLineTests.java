package com.aicall;

import com.aicall.bridge.ChituCtiClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.security.AuthUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 「正在呼叫」即时外呼 on real lines, exercised end to end against stub telephony endpoints:
 * the stub voice-runtime records what the control plane asks for, the stub Chitu CTI OpenAPI answers /open/cti/dial.
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_quickdial_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19998",
        "aicall.voice-runtime.timeout-ms=3000"
})
class QuickDialRealLineTests {

    private static final MediaType JSON = MediaType.APPLICATION_JSON;

    static {
        TelephonyStubs.start();
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @SpyBean
    private ChituCtiClient chituCtiClient;

    @Autowired
    private LiveCallService liveCallService;

    @Autowired
    private SipLineMapper lineMapper;

    @BeforeEach
    void resetStubs() {
        TelephonyStubs.reset();
    }

    @AfterEach
    void disableCtiOpenApi() throws Exception {
        mockMvc.perform(put("/api/v1/admin/configs/cti").cookie(loginAsAdmin())
                        .contentType(JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk());
    }

    @AfterAll
    static void stopStubs() {
        TelephonyStubs.stop();
    }

    @Test
    void quickDialOnChituLineGoesThroughRealCtiChain() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createChituLine(admin, "赤兔实线-即时外呼", "10004_8801", "10004_6001");
        try {
            enableCtiOpenApi(admin);

            // A real line is what makes the overview report an online line, and it is offered with its dial mode
            JsonNode overview = liveOverview(admin);
            assertThat(overview.path("sipOnline").asBoolean()).isTrue();
            assertThat(overview.path("sipExt").asText()).isEqualTo("10004_8801");
            assertThat(overview.path("lines")).anySatisfy(l -> {
                assertThat(l.path("id").asLong()).isEqualTo(lineId);
                assertThat(l.path("dialMode").asText()).isEqualTo("chitu_ws");
            });
            // The line summary is visible to every seat, so it must not carry the extension
            assertThat(overview.path("lines").findValues("wsExt")).isEmpty();

            MvcResult dial = quickDial(admin, lineId, "13800138123", true)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.dialMode").value("chitu_ws"))
                    .andExpect(jsonPath("$.data.intention").value(0))
                    .andExpect(jsonPath("$.data.externalCallId").value("crm-call-1"))
                    .andReturn();
            String callUuid = objectMapper.readTree(dial.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .path("data").path("uuid").asText();

            // The runtime session is provisioned as real media: it must wait for the callee, not auto-answer
            assertThat(TelephonyStubs.starts).hasSize(1);
            Map<String, Object> start = TelephonyStubs.starts.get(0);
            assertThat(start).containsEntry("callUuid", callUuid)
                    .containsEntry("dialMode", "chitu_ws")
                    .containsEntry("realMedia", true)
                    .containsEntry("autoCustomer", false)
                    .containsEntry("phone", "13800138123")
                    .doesNotContainKey("taskId");
            Map<?, ?> line = (Map<?, ?>) start.get("line");
            assertThat(((Number) line.get("id")).longValue()).isEqualTo(lineId);
            assertThat(line.get("dialMode")).isEqualTo("chitu_ws");

            // CTI received one encrypted dial for this line / seat / callee, carrying our call uuid
            assertThat(TelephonyStubs.ctiDials).hasSize(1);
            String[] dialRequest = TelephonyStubs.ctiDials.get(0).split("\\|", -1);
            assertThat(dialRequest[0]).isEqualTo(TelephonyStubs.CTI_API_KEY);
            assertThat(dialRequest[1]).hasSize(64);
            assertThat(chituCtiClient.decryptBody(TelephonyStubs.CTI_API_SECRET, dialRequest[2]))
                    .contains("\"callee\":\"13800138123\"")
                    .contains("\"extension\":\"10004_8801\"")
                    .contains("\"seatNumber\":\"10004_6001\"")
                    .contains("\"callID\":\"" + callUuid + "\"");

            // The runtime learns the CRM callId so the audiows media stream can be correlated later
            assertThat(TelephonyStubs.aliasBinds).singleElement().satisfies(bind -> assertThat(bind)
                    .containsEntry("callUuid", callUuid)
                    .containsEntry("externalCallId", "crm-call-1"));

            // A real line has finite capacity: the second call on a 1-slot line is refused before any dialing
            quickDial(admin, lineId, "13800138124", false)
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.message").value("所选外呼线路并发已满，请稍后再试或更换线路"));
            assertThat(TelephonyStubs.ctiDials).hasSize(1);
            assertThat(TelephonyStubs.starts).hasSize(1);

            // Once the callee answers, text can no longer be injected as if it were the customer speaking
            liveCallService.handleRuntimeEvent("call.answered", Map.of("callUuid", callUuid, "eventId", "evt-answered-1"));
            assertThatThrownBy(() -> liveCallService.customerSay(adminUser(), callUuid, "你们学费多少钱？"))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("实线通话");
            assertThat(TelephonyStubs.controls).noneSatisfy(c -> assertThat(c).containsEntry("action", "customer_say"));
        } finally {
            hangupIfPresent(adminUser(), findLiveCall(admin, "13800138123"));
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialOnSipLineBindsTheCallIdReturnedByTheRuntime() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createSipLine(admin, "SIP实线-即时外呼", "9901", 1);
        try {
            MvcResult dial = quickDial(admin, lineId, "13800138130", false)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.dialMode").value("sip_rtp"))
                    .andExpect(jsonPath("$.data.intention").value(0))
                    .andExpect(jsonPath("$.data.externalCallId").value("sip-call-1"))
                    .andReturn();
            String callUuid = uuidOf(dial);

            Map<String, Object> start = TelephonyStubs.starts.get(0);
            assertThat(start).containsEntry("callUuid", callUuid)
                    .containsEntry("dialMode", "sip_rtp")
                    .containsEntry("realMedia", true)
                    .containsEntry("autoCustomer", false);
            assertThat(((Number) ((Map<?, ?>) start.get("line")).get("id")).longValue()).isEqualTo(lineId);
            // The SIP INVITE is placed by the runtime itself; the Chitu CTI API is not involved at all
            assertThat(TelephonyStubs.ctiDials).isEmpty();
            assertThat(TelephonyStubs.aliasBinds).isEmpty();

            liveCallService.hangup(adminUser(), callUuid);
        } finally {
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialSurfacesTheRuntimeRejectionReasonAndRollsBack() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createSipLine(admin, "SIP实线-未注册", "9902", 1);
        try {
            // The runtime refuses the start itself: unregistered line, line already in a call, ...
            TelephonyStubs.startReject = "SIP 线路「SIP实线-未注册」尚未注册成功（当前状态：auth_failed），请先在线路管理中确认注册状态";

            quickDial(admin, lineId, "13800138140", false)
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.message").value(TelephonyStubs.startReject));

            JsonNode aborted = findLiveCall(admin, "13800138140");
            assertThat(aborted).isNotNull();
            assertThat(aborted.path("intention").asInt()).isEqualTo(9);
            assertThat(aborted.path("endReason").asText()).isEqualTo(TelephonyStubs.startReject);
            assertThat(TelephonyStubs.ctiDials).isEmpty();
            assertThat(TelephonyStubs.aliasBinds).isEmpty();
        } finally {
            TelephonyStubs.startReject = null;
            deleteLine(admin, lineId);
        }
    }

    @Test
    void sipLinesCarryASingleCallWhateverLimitIsRequested() throws Exception {
        Cookie admin = loginAsAdmin();
        MvcResult created = createSipLineResult(admin, "SIP实线-单路", "9903", 5);
        long lineId = objectMapper.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
        try {
            // One SIP registration = one call: the requested limit is capped when the line is saved ...
            assertThat(objectMapper.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8))
                    .path("data").path("concurrencyLimit").asInt()).isEqualTo(1);
            // ... and the line summary offered to the quick-dial dialog says the same
            assertThat(liveOverview(admin).path("lines")).anySatisfy(l -> {
                assertThat(l.path("id").asLong()).isEqualTo(lineId);
                assertThat(l.path("dialMode").asText()).isEqualTo("sip_rtp");
                assertThat(l.path("concurrencyLimit").asInt()).isEqualTo(1);
            });

            MvcResult dial = quickDial(admin, lineId, "13800138141", false)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.dialMode").value("sip_rtp"))
                    .andReturn();
            String callUuid = uuidOf(dial);

            quickDial(admin, lineId, "13800138142", false)
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.message").value("所选外呼线路并发已满，请稍后再试或更换线路"));
            assertThat(TelephonyStubs.starts).hasSize(1);

            // Hanging up frees the single slot again
            liveCallService.hangup(adminUser(), callUuid);
            quickDial(admin, lineId, "13800138142", false).andExpect(status().isOk());
            assertThat(TelephonyStubs.starts).hasSize(2);
            hangupIfPresent(adminUser(), findLiveCall(admin, "13800138142"));
        } finally {
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialRollsBackWhenTheCtiBridgeThrowsInsteadOfAnswering() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createChituLine(admin, "赤兔实线-桥接异常", "10004_8805", "");
        try {
            enableCtiOpenApi(admin);
            doThrow(new IllegalStateException("cti bridge down")).when(chituCtiClient)
                    .dialOutbound(anyString(), anyString(), anyString(), anyString(), anyString());

            quickDial(admin, lineId, "13800138133", false)
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.message").value("赤兔外呼失败: 话路绑定异常（IllegalStateException）"));

            JsonNode aborted = findLiveCall(admin, "13800138133");
            assertThat(aborted.path("intention").asInt()).isEqualTo(9);
            String callUuid = aborted.path("uuid").asText();
            assertThat(TelephonyStubs.controls).anySatisfy(c -> assertThat(c)
                    .containsEntry("callUuid", callUuid)
                    .containsEntry("action", "hangup"));
            assertThat(TelephonyStubs.aliasBinds).isEmpty();
        } finally {
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialRefusesForeignTenantLinesButLetsEmployeesDialOnTheirOwnTenantLines() throws Exception {
        Cookie admin = loginAsAdmin();

        SipLine foreign = new SipLine();
        foreign.setTenantId(2L);
        foreign.setName("外租户实线");
        foreign.setEnabled(1);
        foreign.setMediaTransport("ws");
        foreign.setDialMode("chitu_ws");
        foreign.setSipServer("");
        foreign.setSipPort(5060);
        foreign.setUsername("20001_1001");
        foreign.setWsExt("20001_1001");
        foreign.setVoiceCode("xiaoyun");
        foreign.setConcurrencyLimit(1);
        foreign.setCreatedAt(LocalDateTime.now());
        foreign.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(foreign);
        try {
            quickDial(admin, foreign.getId(), "13800138131", false)
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value("所选外呼线路不存在"));
            assertThat(TelephonyStubs.starts).isEmpty();
            assertThat(TelephonyStubs.ctiDials).isEmpty();
        } finally {
            lineMapper.deleteById(foreign.getId());
        }

        // Same rule as task creation: any member of the tenant may use the tenant's lines
        Cookie employee = loginAs("zhangsan", "123456");
        long lineId = createChituLine(admin, "赤兔实线-员工可用", "10004_8804", "");
        try {
            enableCtiOpenApi(admin);
            quickDial(employee, lineId, "13800138132", false)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.dialMode").value("chitu_ws"))
                    .andExpect(jsonPath("$.data.externalCallId").value("crm-call-1"));
            AuthUser zhangsan = new AuthUser(2L, 1L, "zhangsan", "张顾问", "EMPLOYEE", "10004_1001");
            hangupIfPresent(zhangsan, findLiveCall(admin, "13800138132"));
        } finally {
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialRollsBackWhenCtiRejectsTheRealDial() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createChituLine(admin, "赤兔实线-拒拨", "10004_8802", "");
        try {
            enableCtiOpenApi(admin);
            TelephonyStubs.ctiCode.set(500);
            TelephonyStubs.ctiMsg = "坐席未签入";

            quickDial(admin, lineId, "13800138125", false)
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.message").value("赤兔外呼失败: 坐席未签入"));

            JsonNode aborted = findLiveCall(admin, "13800138125");
            assertThat(aborted).isNotNull();
            assertThat(aborted.path("intention").asInt()).isEqualTo(9);
            assertThat(aborted.path("dialMode").asText()).isEqualTo("chitu_ws");
            assertThat(aborted.path("endReason").asText()).contains("坐席未签入");
            String callUuid = aborted.path("uuid").asText();

            // The provisioned runtime session is released, no callId was ever bound, and no seat was assumed
            assertThat(TelephonyStubs.controls).anySatisfy(c -> assertThat(c)
                    .containsEntry("callUuid", callUuid)
                    .containsEntry("action", "hangup"));
            assertThat(TelephonyStubs.aliasBinds).isEmpty();
            assertThat(chituCtiClient.decryptBody(TelephonyStubs.CTI_API_SECRET,
                    TelephonyStubs.ctiDials.get(0).split("\\|", -1)[2]))
                    .contains("\"extension\":\"10004_8802\"")
                    .contains("\"seatNumber\":\"10004_8802\"");

            // The failed attempt released the line slot: a retry reaches CTI again instead of hitting the cap
            quickDial(admin, lineId, "13800138125", false)
                    .andExpect(status().isBadGateway());
            assertThat(TelephonyStubs.ctiDials).hasSize(2);
        } finally {
            deleteLine(admin, lineId);
        }
    }

    @Test
    void quickDialWithoutRealLineStaysSimulated() throws Exception {
        Cookie admin = loginAsAdmin();

        // Seeded dev lines are all dial_mode=sim: none counts as an online real line
        JsonNode overview = liveOverview(admin);
        assertThat(overview.path("sipOnline").asBoolean()).isFalse();
        assertThat(overview.path("lines")).isNotEmpty()
                .allSatisfy(l -> assertThat(l.path("dialMode").asText()).isEqualTo("sim"));

        // Unbound quick dial is the simulated call that existed before, auto-customer included
        MvcResult unboundDial = quickDial(admin, null, "13800138126", true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dialMode").value("sim"))
                .andExpect(jsonPath("$.data.taskName").value("即时外呼"))
                .andReturn();
        String unboundUuid = objectMapper.readTree(unboundDial.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("uuid").asText();
        Map<String, Object> unbound = TelephonyStubs.starts.get(0);
        assertThat(unbound).containsEntry("callUuid", unboundUuid)
                .containsEntry("dialMode", "sim")
                .containsEntry("realMedia", false)
                .containsEntry("autoCustomer", true);
        assertThat(unbound).doesNotContainKey("line");

        // A sim line still carries its voice profile to the runtime but is answered there; CTI is never touched
        long simLineId = overview.path("lines").get(0).path("id").asLong();
        MvcResult simDial = quickDial(admin, simLineId, "13800138127", false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dialMode").value("sim"))
                .andReturn();
        String simUuid = objectMapper.readTree(simDial.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("uuid").asText();
        Map<String, Object> bound = TelephonyStubs.starts.get(1);
        assertThat(bound).containsEntry("callUuid", simUuid)
                .containsEntry("dialMode", "sim")
                .containsEntry("realMedia", false)
                .containsEntry("autoCustomer", false);
        assertThat(((Number) ((Map<?, ?>) bound.get("line")).get("id")).longValue()).isEqualTo(simLineId);
        assertThat(TelephonyStubs.ctiDials).isEmpty();

        // Simulated calls keep the manual「模拟客户应答」path
        liveCallService.handleRuntimeEvent("call.answered", Map.of("callUuid", simUuid, "eventId", "evt-sim-1"));
        mockMvc.perform(post("/api/v1/calls/live/" + simUuid + "/customer-say").cookie(admin)
                        .contentType(JSON)
                        .content("{\"text\":\"你们学费多少钱\"}"))
                .andExpect(status().isOk());
        assertThat(TelephonyStubs.controls).anySatisfy(c -> assertThat(c)
                .containsEntry("callUuid", simUuid)
                .containsEntry("action", "customer_say"));

        liveCallService.hangup(adminUser(), simUuid);
        liveCallService.hangup(adminUser(), unboundUuid);
    }

    @Test
    void quickDialRejectsBlankNumberAndDisabledOrUnknownLinesBeforeProvisioning() throws Exception {
        Cookie admin = loginAsAdmin();
        long lineId = createChituLine(admin, "赤兔实线-停用", "10004_8803", "");
        try {
            mockMvc.perform(post("/api/v1/lines/" + lineId + "/power").cookie(admin)
                            .contentType(JSON)
                            .content("{\"enabled\":false}"))
                    .andExpect(status().isOk());

            quickDial(admin, null, "   ", false)
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value("请输入有效电话号码"));
            quickDial(admin, lineId, "13800138128", false)
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value("所选外呼线路已停用，请先在线路管理中启用"));
            quickDial(admin, 999999L, "13800138129", false)
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.message").value("所选外呼线路不存在"));

            assertThat(TelephonyStubs.starts).isEmpty();
            assertThat(TelephonyStubs.ctiDials).isEmpty();
        } finally {
            deleteLine(admin, lineId);
        }
    }

    private Cookie loginAsAdmin() throws Exception {
        return loginAs("admin", "admin123456");
    }

    private Cookie loginAs(String username, String password) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        return r.getResponse().getCookie("AICALL_SESSION");
    }

    private long createChituLine(Cookie admin, String name, String wsExt, String ctiSeatNumber) throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/admin/lines").cookie(admin)
                        .contentType(JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", name,
                                "dialMode", "chitu_ws",
                                "username", wsExt,
                                "wsExt", wsExt,
                                "ctiSeatNumber", ctiSeatNumber,
                                "concurrencyLimit", 1
                        ))))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data").path("id").asLong();
    }

    private long createSipLine(Cookie admin, String name, String sipUser, int concurrencyLimit) throws Exception {
        return objectMapper.readTree(createSipLineResult(admin, name, sipUser, concurrencyLimit)
                        .getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
    }

    private MvcResult createSipLineResult(Cookie admin, String name, String sipUser, int concurrencyLimit) throws Exception {
        return mockMvc.perform(post("/api/v1/admin/lines").cookie(admin)
                        .contentType(JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", name,
                                "dialMode", "sip_rtp",
                                "mediaTransport", "rtp",
                                "sipServer", "10.0.0.250",
                                "sipPort", 5060,
                                "username", sipUser,
                                "password", "sip-secret",
                                "concurrencyLimit", concurrencyLimit
                        ))))
                .andExpect(status().isOk())
                .andReturn();
    }

    private String uuidOf(MvcResult dialResult) throws Exception {
        return objectMapper.readTree(dialResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("uuid").asText();
    }

    private void deleteLine(Cookie admin, long lineId) throws Exception {
        mockMvc.perform(delete("/api/v1/admin/lines/" + lineId).cookie(admin)).andExpect(status().isOk());
    }

    private void enableCtiOpenApi(Cookie admin) throws Exception {
        mockMvc.perform(put("/api/v1/admin/configs/cti").cookie(admin)
                        .contentType(JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "baseUrl", "http://127.0.0.1:" + TelephonyStubs.CTI_PORT,
                                "apiKey", TelephonyStubs.CTI_API_KEY,
                                "apiSecret", TelephonyStubs.CTI_API_SECRET,
                                "dialPath", "/open/cti/dial"
                        ))))
                .andExpect(status().isOk());
    }

    private ResultActions quickDial(Cookie admin, Long lineId, String phone, boolean autoCustomer) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("phone", phone);
        if (lineId != null) body.put("lineId", lineId);
        body.put("autoCustomer", autoCustomer);
        return mockMvc.perform(post("/api/v1/calls/live/quick-dial").cookie(admin)
                .contentType(JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private JsonNode liveOverview(Cookie admin) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/calls/live").cookie(admin))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data").path("overview");
    }

    private JsonNode findLiveCall(Cookie admin, String phone) throws Exception {
        JsonNode calls = objectMapper.readTree(mockMvc.perform(get("/api/v1/calls/live").cookie(admin))
                        .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("calls");
        for (JsonNode c : calls) {
            if (phone.equals(c.path("phone").asText())) return c;
        }
        return null;
    }

    private static AuthUser adminUser() {
        return new AuthUser(1L, 1L, "admin", "系统管理员", "ADMIN", "");
    }

    /** Test hygiene: a call left ringing would only be reaped a minute later and linger in later snapshots. */
    private void hangupIfPresent(AuthUser owner, JsonNode call) {
        if (call != null && call.path("intention").asInt() != 9) {
            liveCallService.hangup(owner, call.path("uuid").asText());
        }
    }

    /** Stub voice-runtime (records requests, accepts everything) and stub Chitu CTI OpenAPI (configurable dial result). */
    static final class TelephonyStubs {
        static final int RUNTIME_PORT = 19998;
        static final int CTI_PORT = 19997;
        static final String CTI_API_KEY = "quick-dial-key";
        static final String CTI_API_SECRET = "quick-dial-secret-0123456789";

        static final List<Map<String, Object>> starts = new CopyOnWriteArrayList<>();
        static final List<Map<String, Object>> aliasBinds = new CopyOnWriteArrayList<>();
        static final List<Map<String, Object>> controls = new CopyOnWriteArrayList<>();
        /** api-key | signature | ciphertext for every /open/cti/dial the control plane sent */
        static final List<String> ctiDials = new CopyOnWriteArrayList<>();
        static final AtomicInteger ctiCode = new AtomicInteger(200);
        static volatile String ctiMsg = "ok";
        /** When set, /internal/v1/calls/start answers 502 {"detail": ...} like the real runtime refusing a call */
        static volatile String startReject;

        private static final ObjectMapper JSON_MAPPER = new ObjectMapper();
        private static HttpServer runtimeServer;
        private static HttpServer ctiServer;
        private static ExecutorService pool;

        static synchronized void start() {
            if (runtimeServer != null) return;
            try {
                pool = Executors.newCachedThreadPool();
                runtimeServer = HttpServer.create(new InetSocketAddress("127.0.0.1", RUNTIME_PORT), 0);
                runtimeServer.createContext("/", TelephonyStubs::handleRuntime);
                runtimeServer.setExecutor(pool);
                runtimeServer.start();
                ctiServer = HttpServer.create(new InetSocketAddress("127.0.0.1", CTI_PORT), 0);
                ctiServer.createContext("/", TelephonyStubs::handleCtiDial);
                ctiServer.setExecutor(pool);
                ctiServer.start();
            } catch (IOException e) {
                throw new IllegalStateException("Unable to start telephony stubs", e);
            }
        }

        static synchronized void stop() {
            if (runtimeServer != null) runtimeServer.stop(0);
            if (ctiServer != null) ctiServer.stop(0);
            if (pool != null) pool.shutdownNow();
            runtimeServer = null;
            ctiServer = null;
            pool = null;
        }

        static void reset() {
            starts.clear();
            aliasBinds.clear();
            controls.clear();
            ctiDials.clear();
            ctiCode.set(200);
            ctiMsg = "ok";
            startReject = null;
        }

        private static void handleRuntime(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            Map<String, Object> body = readJson(exchange);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", true);
            if ("/internal/v1/calls/start".equals(path)) {
                starts.add(body);
                String reject = startReject;
                if (reject != null) {
                    writeJson(exchange, 502, Map.of("detail", reject));
                    return;
                }
                out.put("accepted", true);
                out.put("callUuid", body.get("callUuid"));
                // Like the real runtime, a sip_rtp start answers with the call-id of the INVITE it just sent
                if ("sip_rtp".equals(body.get("dialMode"))) {
                    out.put("externalCallId", "sip-call-" + starts.size());
                }
            } else if (path.startsWith("/internal/v1/calls/")) {
                String callUuid = path.split("/")[4];
                if (path.endsWith("/alias")) {
                    body.put("callUuid", callUuid);
                    aliasBinds.add(body);
                } else if (path.endsWith("/control")) {
                    body.put("callUuid", callUuid);
                    controls.add(body);
                    out.put("ended", true);
                }
            } else if ("/internal/v1/lines/status".equals(path)) {
                out.put("lines", Map.of());
            }
            writeJson(exchange, out);
        }

        private static void handleCtiDial(HttpExchange exchange) throws IOException {
            String ciphertext = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.US_ASCII);
            ctiDials.add(exchange.getRequestHeaders().getFirst("api-key") + "|"
                    + exchange.getRequestHeaders().getFirst("signature") + "|" + ciphertext);
            Map<String, Object> out = new LinkedHashMap<>();
            int code = ctiCode.get();
            out.put("code", code);
            out.put("msg", ctiMsg);
            if (code == 200) {
                out.put("data", Map.of("callId", "crm-call-" + ctiDials.size()));
            }
            writeJson(exchange, out);
        }

        private static Map<String, Object> readJson(HttpExchange exchange) throws IOException {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            if (raw.length == 0) return new LinkedHashMap<>();
            return JSON_MAPPER.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<>() {});
        }

        private static void writeJson(HttpExchange exchange, Map<String, Object> out) throws IOException {
            writeJson(exchange, 200, out);
        }

        private static void writeJson(HttpExchange exchange, int status, Map<String, Object> out) throws IOException {
            byte[] bytes = JSON_MAPPER.writeValueAsBytes(out);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }
}
