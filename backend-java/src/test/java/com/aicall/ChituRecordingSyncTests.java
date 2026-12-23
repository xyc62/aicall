package com.aicall;

import com.aicall.bridge.ChituNativeCtiWsClient;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.service.SystemConfigService;
import com.aicall.module.dial.entity.CallRecord;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.CallRecordMapper;
import com.aicall.module.dial.mapper.DialLeadMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.aicall.module.dial.service.ChituRecordingSyncService;
import com.aicall.module.dial.service.LiveCallService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_chitu_rec_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class ChituRecordingSyncTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private SystemConfigService configService;

    @Autowired
    private CallRecordMapper recordMapper;

    @Autowired
    private ChituRecordingSyncService syncService;

    @Autowired
    private SipLineMapper lineMapper;

    @Autowired
    private DialTaskMapper taskMapper;

    @Autowired
    private DialLeadMapper leadMapper;

    @Autowired
    private LiveCallService liveCallService;

    private HttpServer mockServer;

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
            mockServer = null;
        }
    }

    private Cookie loginAsAdmin() throws Exception {
        MvcResult r = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"admin123456\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return r.getResponse().getCookie("AICALL_SESSION");
    }

    @Test
    void replacesLocalRecordingAfterTenMinutesAndProxiesRemoteAudio() throws Exception {
        AtomicReference<JsonNode> capturedReq = new AtomicReference<>();
        byte[] fakeMp3 = "ID3-MOCK-CHITU-MP3-PAYLOAD-0123456789".getBytes(StandardCharsets.UTF_8);

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockServer.getAddress().getPort();

        mockServer.createContext("/6.0.x/query/queryCallRecordDetail", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqJson = objectMapper.readTree(bodyBytes);
            capturedReq.set(reqJson);
            String actionId = reqJson.path("actionID").asText("");
            String callId = reqJson.path("callId").asText("");
            String resp = objectMapper.writeValueAsString(Map.of(
                    "code", 200,
                    "message", "success!",
                    "actionID", actionId,
                    "data", new Object[]{
                            Map.of(
                                    "id", "101",
                                    "callId", callId,
                                    "filename", "records/2026/12/chitu-call-101.mp3"
                            )
                    }
            ));
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        });

        mockServer.createContext("/records/2026/12/chitu-call-101.mp3", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "audio/mpeg");
            exchange.sendResponseHeaders(200, fakeMp3.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(fakeMp3);
            }
        });
        mockServer.start();

        String baseUrl = "http://127.0.0.1:" + port;
        configService.updateSection("cti", Map.<String, Object>of(
                "recordQueryBaseUrl", baseUrl,
                "recordAudioBaseUrl", baseUrl
        ), "admin");

        LocalDateTime now = LocalDateTime.now();

        // 1. Ended 3 minutes ago -> must NOT be replaced yet (< 10 min)
        CallRecord fresh = new CallRecord();
        fresh.setTenantId(1L);
        fresh.setCallUuid("call-fresh-3m");
        fresh.setExternalCallId("chitu-ext-fresh-001");
        fresh.setOwnerUserId(1L);
        fresh.setDirection("outbound");
        fresh.setPhone("13800138011");
        fresh.setCustomerName("近端测试");
        fresh.setStatus("ended");
        fresh.setOutcome("正常挂断");
        fresh.setDurationSec(20);
        fresh.setRounds(2);
        fresh.setGrade("B类(一般)");
        fresh.setAudioPath("/internal/v1/recordings/call-fresh-3m.wav");
        fresh.setStartedAt(now.minusMinutes(4));
        fresh.setAnsweredAt(now.minusMinutes(4));
        fresh.setEndedAt(now.minusMinutes(3));
        fresh.setCreatedAt(now.minusMinutes(4));
        recordMapper.insert(fresh);

        // 2. Ended 15 minutes ago -> must be queried and replaced with Chitu remote URL
        CallRecord ready = new CallRecord();
        ready.setTenantId(1L);
        ready.setCallUuid("call-ready-15m");
        ready.setExternalCallId("a3abca1e-1870-11ed-998f-8bc0fe775e28");
        ready.setOwnerUserId(1L);
        ready.setDirection("outbound");
        ready.setPhone("13800138012");
        ready.setCustomerName("远端替换测试");
        ready.setStatus("ended");
        ready.setOutcome("正常挂断");
        ready.setDurationSec(45);
        ready.setRounds(4);
        ready.setGrade("A类(较强)");
        ready.setAudioPath("/internal/v1/recordings/call-ready-15m.wav");
        ready.setStartedAt(now.minusMinutes(16));
        ready.setAnsweredAt(now.minusMinutes(16));
        ready.setEndedAt(now.minusMinutes(15));
        ready.setCreatedAt(now.minusMinutes(16));
        recordMapper.insert(ready);

        syncService.syncPendingRecordings();

        // Verify fresh call was untouched
        CallRecord freshAfter = recordMapper.selectById(fresh.getId());
        assertThat(freshAfter.getAudioPath()).isEqualTo("/internal/v1/recordings/call-fresh-3m.wav");

        // Verify ready call was queried with callId + actionID and replaced
        assertThat(capturedReq.get()).isNotNull();
        assertThat(capturedReq.get().path("callId").asText()).isEqualTo("a3abca1e-1870-11ed-998f-8bc0fe775e28");
        assertThat(capturedReq.get().path("actionID").asText()).isNotBlank();

        CallRecord readyAfter = recordMapper.selectById(ready.getId());
        assertThat(readyAfter.getAudioPath()).isEqualTo(baseUrl + "/records/2026/12/chitu-call-101.mp3");

        // Verify /api/v1/calls/records/{uuid}/audio proxies the Chitu MP3 with audio/mpeg Content-Type
        Cookie admin = loginAsAdmin();
        MvcResult audioRes = mockMvc.perform(get("/api/v1/calls/records/call-ready-15m/audio").cookie(admin))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "audio/mpeg"))
                .andReturn();
        assertThat(audioRes.getResponse().getContentAsByteArray()).isEqualTo(fakeMp3);
    }

    @Test
    void fallsBackTo618QueryCallRecordsWhen620MissesSipCallId() throws Exception {
        AtomicReference<JsonNode> captured618Req = new AtomicReference<>();

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockServer.getAddress().getPort();

        // 6.20 returns empty array (simulating sip_rtp client Call-ID not recognized by Chitu)
        mockServer.createContext("/6.0.x/query/queryCallRecordDetail", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqJson = objectMapper.readTree(bodyBytes);
            String resp = objectMapper.writeValueAsString(Map.of(
                    "code", 200, "message", "success!", "actionID", reqJson.path("actionID").asText(""), "data", new Object[0]
            ));
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });

        // 6.18 returns the real Chitu record by tenantId + extension + dnis + time window
        LocalDateTime now = LocalDateTime.now();
        String startStamp = now.minusMinutes(16).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        mockServer.createContext("/6.0.x/query/queryCallRecords", exchange -> {
            byte[] bodyBytes = exchange.getRequestBody().readAllBytes();
            JsonNode reqJson = objectMapper.readTree(bodyBytes);
            captured618Req.set(reqJson);
            String resp = objectMapper.writeValueAsString(Map.of(
                    "code", 200,
                    "message", "success!",
                    "actionID", reqJson.path("actionID").asText(""),
                    "data", new Object[]{
                            Map.of(
                                    "id", "202",
                                    "ctiCallId", "1d6c27c6-fdbf-11f1-9408-b30129c3e4ee",
                                    "filename", "records/2026/12/chitu-618-real.mp3",
                                    "hangupCause", "recv_bye",
                                    "billsec", 42,
                                    "startStamp", startStamp
                            )
                    }
            ));
            byte[] out = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(out); }
        });
        mockServer.start();

        String baseUrl = "http://127.0.0.1:" + port;
        configService.updateSection("cti", Map.<String, Object>of(
                "recordQueryBaseUrl", baseUrl,
                "recordAudioBaseUrl", baseUrl
        ), "admin");

        SipLine sipLine = new SipLine();
        sipLine.setTenantId(1L);
        sipLine.setName("AI002-618测试");
        sipLine.setEnabled(1);
        sipLine.setMediaTransport("sip_rtp");
        sipLine.setDialMode("sip_rtp");
        sipLine.setSipServer("112.124.47.134");
        sipLine.setSipPort(6060);
        sipLine.setUsername("10021_1002");
        sipLine.setConcurrencyLimit(1);
        sipLine.setCreatedAt(now);
        sipLine.setUpdatedAt(now);
        lineMapper.insert(sipLine);

        CallRecord rec = new CallRecord();
        rec.setTenantId(1L);
        rec.setCallUuid("call-sip-618-fallback");
        rec.setExternalCallId("bc8b4859-8b52-4803-8716-f267f763bfec"); // client SIP Call-ID
        rec.setLineId(sipLine.getId());
        rec.setOwnerUserId(1L);
        rec.setDirection("outbound");
        rec.setPhone("19225890936");
        rec.setCustomerName("618反查测试");
        rec.setStatus("ended");
        rec.setOutcome("通话结束");
        rec.setDurationSec(42);
        rec.setRounds(3);
        rec.setGrade("B类(一般)");
        rec.setAudioPath("/internal/v1/recordings/call-sip-618-fallback.wav");
        rec.setStartedAt(now.minusMinutes(16));
        rec.setAnsweredAt(now.minusMinutes(16));
        rec.setEndedAt(now.minusMinutes(15));
        rec.setCreatedAt(now.minusMinutes(16));
        recordMapper.insert(rec);

        syncService.syncPendingRecordings();

        assertThat(captured618Req.get()).isNotNull();
        assertThat(captured618Req.get().path("tenantId").asText()).isEqualTo("10021");
        assertThat(captured618Req.get().path("extension").asText()).isEqualTo("10021_1002");
        assertThat(captured618Req.get().path("dnis").asText()).isEqualTo("19225890936");

        CallRecord updated = recordMapper.selectById(rec.getId());
        assertThat(updated.getExternalCallId()).isEqualTo("1d6c27c6-fdbf-11f1-9408-b30129c3e4ee");
        assertThat(updated.getAudioPath()).isEqualTo(baseUrl + "/records/2026/12/chitu-618-real.mp3");
        assertThat(updated.getOutcome()).isEqualTo("被叫挂断");
    }

    @Test
    void ctiEvents505AlignCallIdAnd515EarlyReleaseWithUnretryableNoRedial() {
        LocalDateTime now = LocalDateTime.now();
        SipLine sipLine = new SipLine();
        sipLine.setTenantId(1L);
        sipLine.setName("AI002-CTI事件测试");
        sipLine.setEnabled(1);
        sipLine.setMediaTransport("sip_rtp");
        sipLine.setDialMode("sip_rtp");
        sipLine.setSipServer("112.124.47.134");
        sipLine.setSipPort(6060);
        sipLine.setUsername("10021_1002");
        sipLine.setConcurrencyLimit(1);
        sipLine.setCreatedAt(now);
        sipLine.setUpdatedAt(now);
        lineMapper.insert(sipLine);

        DialTask task = new DialTask();
        task.setTenantId(1L);
        task.setOwnerUserId(1L);
        task.setName("CTI事件测试任务");
        task.setScriptId(1L);
        task.setLineId(sipLine.getId());
        task.setStatus("running");
        task.setConcurrency(1);
        task.setRetryJson("{\"maxRetry\":2,\"intervalMin\":15}");
        task.setTotalCount(1);
        task.setDoneCount(0);
        task.setConnectedCount(0);
        task.setIntentAbCount(0);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskMapper.insert(task);

        DialLead lead = new DialLead();
        lead.setTenantId(1L);
        lead.setTaskId(task.getId());
        lead.setBatchNo("CTI-EVT-B1");
        lead.setPhone("13911112222");
        lead.setCustomerName("空号测试");
        lead.setStatus("calling");
        lead.setRetryCount(0);
        lead.setLastCallUuid("call-cti-evt-01");
        lead.setCreatedAt(now);
        lead.setUpdatedAt(now);
        leadMapper.insert(lead);

        LiveCallService.LiveCallState st = liveCallService.registerDialingCall(
                1L, 1L, task, lead, "测试话术", "call-cti-evt-01", "outbound", "sip_rtp", "sip-client-uuid-999"
        );

        // 1. 505 aligns real Chitu callID while keeping original SIP Call-ID routable as alias
        liveCallService.onCtiCallEvent(new ChituNativeCtiWsClient.CtiCallEvent(
                505, "10021", "10021_1002", "10021_1002", "13911112222", "chitu-real-id-505", 3, "", "", 0, 0
        ));
        assertThat(st.externalCallId).isEqualTo("chitu-real-id-505");
        assertThat(liveCallService.findActiveByExternalCallId("sip-client-uuid-999")).isNotNull();
        assertThat(liveCallService.findActiveByExternalCallId("chitu-real-id-505")).isNotNull();

        // 2. 515 with UNALLOCATED_NUMBER ends ringing call immediately AND marks lead done (no retry!)
        liveCallService.onCtiCallEvent(new ChituNativeCtiWsClient.CtiCallEvent(
                515, "10021", "10021_1002", "10021_1002", "13911112222", "chitu-real-id-505", 3, "UNALLOCATED_NUMBER", "", 0, 0
        ));
        assertThat(st.intention).isEqualTo(9);
        assertThat(st.endReason).isEqualTo("空号");

        DialLead afterLead = leadMapper.selectById(lead.getId());
        assertThat(afterLead.getStatus()).isEqualTo("done");
        assertThat(afterLead.getNextRetryAt()).isNull();
    }
}
