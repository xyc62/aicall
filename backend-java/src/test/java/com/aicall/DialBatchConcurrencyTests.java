package com.aicall;

import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.DialLeadMapper;
import com.aicall.module.dial.mapper.DialTaskMapper;
import com.aicall.module.dial.service.CallRecordService;
import com.aicall.module.dial.service.DialService;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("dev")
class DialBatchConcurrencyTests {

    private static HttpServer mockRuntime;
    private static int mockPort;
    private static final AtomicInteger startCallsCount = new AtomicInteger(0);
    private static final AtomicReference<String> nextStartMode = new AtomicReference<>("ok");

    @BeforeAll
    static void startMockRuntime() throws Exception {
        mockRuntime = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockPort = mockRuntime.getAddress().getPort();

        mockRuntime.createContext("/internal/v1/lines/status", ex -> {
            byte[] body = "{\"lines\":{}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        mockRuntime.createContext("/internal/v1/calls/start", ex -> {
            startCallsCount.incrementAndGet();
            String mode = nextStartMode.get();
            byte[] body;
            int status;
            if ("lead_fail".equals(mode)) {
                status = 502;
                body = "{\"detail\":\"被叫号码空号 404\"}".getBytes(StandardCharsets.UTF_8);
            } else if ("infra_fail".equals(mode)) {
                status = 502;
                body = "{\"detail\":\"SIP 线路尚未注册成功\"}".getBytes(StandardCharsets.UTF_8);
            } else {
                status = 200;
                body = "{\"accepted\":true,\"externalCallId\":\"sip-cid-1001\"}".getBytes(StandardCharsets.UTF_8);
            }
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        mockRuntime.createContext("/internal/v1/calls/", ex -> {
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });

        mockRuntime.start();
    }

    @AfterAll
    static void stopMockRuntime() {
        if (mockRuntime != null) {
            mockRuntime.stop(0);
        }
    }

    @DynamicPropertySource
    static void overrideProps(DynamicPropertyRegistry reg) {
        reg.add("spring.datasource.url", () -> "jdbc:h2:mem:aicall_batch_sip_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1");
        reg.add("aicall.voice-runtime.base-url", () -> "http://127.0.0.1:" + mockPort);
    }

    @Autowired private DialService dialService;
    @Autowired private LiveCallService liveCallService;
    @Autowired private CallRecordService callRecordService;
    @Autowired private SipLineMapper lineMapper;
    @Autowired private BotScriptMapper scriptMapper;
    @Autowired private DialTaskMapper taskMapper;
    @Autowired private DialLeadMapper leadMapper;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void sipLineEnforcesSingleConcurrencyCooldownAndBatchBinding() throws Exception {
        AuthUser admin = new AuthUser(1L, 1L, "admin", "管理员", "admin", "默认企业");
        BotScript script = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().eq(BotScript::getTenantId, 1L)).get(0);

        SipLine sipLine = new SipLine();
        sipLine.setTenantId(1L);
        sipLine.setName("张顾问真实SIP");
        sipLine.setEnabled(1);
        sipLine.setMediaTransport("sip_rtp");
        sipLine.setDialMode("sip_rtp");
        sipLine.setSipServer("10.0.0.8");
        sipLine.setSipPort(5060);
        sipLine.setUsername("8001");
        sipLine.setOwnerUserId(1L);
        sipLine.setConcurrencyLimit(5);
        sipLine.setCreatedAt(LocalDateTime.now());
        sipLine.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(sipLine);

        // 1) Unbound batch import + bindBatchToTask
        Map<String, Object> imported = dialService.importLeads(admin, null, "UNBOUND-B1",
                "13800138101,客户A,杭州\n13800138102,客户B,宁波");
        assertEquals(2, imported.get("imported"));

        // 2) Create task without explicit lineId -> auto-resolves owner's real SIP line & clamps concurrency to 1
        Map<String, Object> created = dialService.createTask(admin, Map.of(
                "name", "真实SIP批量任务",
                "scriptId", script.getId(),
                "concurrency", 5,
                "scheduleStart", "00:00",
                "scheduleEnd", "23:59",
                "maxRetry", 1,
                "retryIntervalMin", 15,
                "bindBatchNo", "UNBOUND-B1"
        ));
        @SuppressWarnings("unchecked")
        Map<String, Object> taskView = (Map<String, Object>) created.get("task");
        Long taskId = ((Number) taskView.get("id")).longValue();
        assertEquals(sipLine.getId(), ((Number) taskView.get("lineId")).longValue());
        assertEquals(1, ((Number) taskView.get("concurrency")).intValue());
        assertEquals(2, ((Number) taskView.get("total")).intValue());

        // 3) Start task -> only 1 call dispatched simultaneously even though 2 leads are pending
        startCallsCount.set(0);
        nextStartMode.set("ok");
        dialService.setTaskStatus(admin, taskId, "running");
        Thread.sleep(250);
        assertEquals(1, startCallsCount.get(), "SIP line must dispatch strictly 1 call at a time");
        assertEquals(1, liveCallService.countActiveCallsForLine(sipLine.getId()));

        // 4) Hangup that unanswered call -> line enters 5s cooldown & lead is scheduled for retry (pending + next_retry_at)
        List<DialLead> taskLeads = leadMapper.selectList(new LambdaQueryWrapper<DialLead>()
                .eq(DialLead::getTaskId, taskId).orderByAsc(DialLead::getId));
        DialLead firstLead = taskLeads.get(0);
        assertEquals("calling", firstLead.getStatus());
        liveCallService.hangup(admin, firstLead.getLastCallUuid());
        assertTrue(liveCallService.isLineInCooldown(sipLine.getId()), "Line must enter cooldown immediately after hangup");

        // During cooldown, scheduler tick must NOT dial the second lead
        dialService.scheduledDispatchTick();
        Thread.sleep(150);
        assertEquals(1, startCallsCount.get(), "No new call should be dialed while line is in cooldown");

        // 5) Clear cooldown, simulate single-lead 404 failure -> task stays running (NOT paused!)
        liveCallService.clearLineCooldown(sipLine.getId());
        nextStartMode.set("lead_fail");
        dialService.scheduledDispatchTick();
        Thread.sleep(250);
        assertEquals(2, startCallsCount.get());
        DialTask afterLeadFail = taskMapper.selectById(taskId);
        assertEquals("running", afterLeadFail.getStatus(), "Single lead 404 must NOT pause the entire batch task");

        // 6) Schedule window check
        assertTrue(dialService.isWithinScheduleWindow("{\"start\":\"08:30\",\"end\":\"21:00\"}", LocalTime.of(10, 0)));
        assertFalse(dialService.isWithinScheduleWindow("{\"start\":\"08:30\",\"end\":\"21:00\"}", LocalTime.of(22, 30)));

        // 7) Infrastructure failure (SIP unregistered) pauses task and writes pause_reason
        jdbcTemplate.update("UPDATE dial_lead SET status = 'pending', next_retry_at = NULL WHERE id = ?", firstLead.getId());
        liveCallService.clearLineCooldown(sipLine.getId());
        nextStartMode.set("infra_fail");
        dialService.scheduledDispatchTick();
        Thread.sleep(250);
        DialTask afterInfraFail = taskMapper.selectById(taskId);
        assertEquals("paused", afterInfraFail.getStatus());
        assertTrue(afterInfraFail.getPauseReason().contains("尚未注册"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void unansweredSipTimeoutReportsNotConnectedZeroDurationAndExposesNextRetryAt() throws Exception {
        AuthUser admin = new AuthUser(1L, 1L, "admin", "管理员", "admin", "默认企业");
        BotScript script = scriptMapper.selectList(new LambdaQueryWrapper<BotScript>().eq(BotScript::getTenantId, 1L)).get(0);

        SipLine sipLine = new SipLine();
        sipLine.setTenantId(1L);
        sipLine.setName("超时测试SIP");
        sipLine.setEnabled(1);
        sipLine.setMediaTransport("sip_rtp");
        sipLine.setDialMode("sip_rtp");
        sipLine.setSipServer("10.0.0.9");
        sipLine.setSipPort(5060);
        sipLine.setUsername("8002");
        sipLine.setOwnerUserId(null);
        sipLine.setConcurrencyLimit(1);
        sipLine.setCreatedAt(LocalDateTime.now());
        sipLine.setUpdatedAt(LocalDateTime.now());
        lineMapper.insert(sipLine);

        dialService.importLeads(admin, null, "BATCH-RETRY-CHECK", "13900139001,测试客户,上海");
        Map<String, Object> created = dialService.createTask(admin, Map.of(
                "name", "未接通状态核验任务",
                "scriptId", script.getId(),
                "lineId", sipLine.getId(),
                "concurrency", 1,
                "scheduleStart", "00:00",
                "scheduleEnd", "23:59",
                "maxRetry", 1,
                "retryIntervalMin", 30,
                "bindBatchNo", "BATCH-RETRY-CHECK"
        ));
        Long taskId = ((Number) ((Map<String, Object>) created.get("task")).get("id")).longValue();

        nextStartMode.set("ok");
        dialService.setTaskStatus(admin, taskId, "running");
        Thread.sleep(250);

        DialLead lead = leadMapper.selectOne(new LambdaQueryWrapper<DialLead>()
                .eq(DialLead::getTaskId, taskId));
        assertNotNull(lead);
        assertEquals("calling", lead.getStatus());
        String callUuid = lead.getLastCallUuid();
        assertNotNull(callUuid);

        // Simulate 30s SIP no-answer timeout without call.answered
        Thread.sleep(1100);
        liveCallService.handleRuntimeEvent("call.ended", Map.of(
                "callUuid", callUuid,
                "endReason", "SIP 外呼无应答（30 秒内对端未接听）"
        ));

        // 1) Call record must have durationSec == 0 and statusLabel == 未接通
        Map<String, Object> recPage = callRecordService.listRecords(admin, callUuid, null, null, null, 1, 10);
        List<Map<String, Object>> records = (List<Map<String, Object>>) recPage.get("records");
        assertEquals(1, records.size());
        assertEquals(0, ((Number) records.get(0).get("durationSec")).intValue());
        assertEquals("未接通", records.get(0).get("statusLabel"));

        // 2) Historical unanswered row with legacy duration_sec=30 & answered_at=NULL must still display 未接通
        jdbcTemplate.update("UPDATE call_record SET duration_sec = 30 WHERE call_uuid = ?", callUuid);
        Map<String, Object> legacyRecPage = callRecordService.listRecords(admin, callUuid, null, null, null, 1, 10);
        List<Map<String, Object>> legacyRecords = (List<Map<String, Object>>) legacyRecPage.get("records");
        assertEquals("未接通", legacyRecords.get(0).get("statusLabel"));

        // 3) Lead list API exposes retryCount=1, non-empty nextRetryAt, and batch retrying=1
        Map<String, Object> leadRes = dialService.listLeads(admin, taskId, null, "13900139001");
        List<Map<String, Object>> leads = (List<Map<String, Object>>) leadRes.get("leads");
        assertEquals(1, leads.size());
        assertEquals("pending", leads.get(0).get("status"));
        assertEquals(1, ((Number) leads.get(0).get("retryCount")).intValue());
        assertFalse(String.valueOf(leads.get(0).get("nextRetryAt")).isBlank());
        List<Map<String, Object>> batches = (List<Map<String, Object>>) leadRes.get("batches");
        Map<String, Object> targetBatch = batches.stream()
                .filter(b -> "BATCH-RETRY-CHECK".equals(b.get("batchNo")))
                .findFirst().orElseThrow();
        assertEquals(1, ((Number) targetBatch.get("retrying")).intValue());
    }
}
