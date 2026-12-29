package com.aicall;

import com.aicall.module.dial.service.ExternalBlacklistService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 名单导入接入从库（firsttime）黑名单。从库用独立内存 H2 模拟，与主库数据源互不干扰。
 * batch-size 设为 2 以覆盖分批查询路径。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_ext_blacklist_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.external-blacklist.enabled=true",
        "aicall.external-blacklist.url=jdbc:h2:mem:ext_firsttime_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.external-blacklist.driver-class-name=org.h2.Driver",
        "aicall.external-blacklist.username=sa",
        "aicall.external-blacklist.password=",
        "aicall.external-blacklist.batch-size=2",
        "aicall.external-blacklist.fail-open=false"
})
class ExternalBlacklistImportTests {
    private static final String EXT_URL = "jdbc:h2:mem:ext_firsttime_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1";
    private static final String BATCH_NO = "EXT-BL-TEST";

    private static final String NORMAL = "13900009999";
    private static final String BL_1 = "13900000001";
    private static final String BL_2 = "13900000002";
    private static final String BL_3 = "13900000003";
    private static final String BL_4 = "13900000004";
    private static final String BL_5 = "13900000005";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ExternalBlacklistService externalBlacklistService;

    @BeforeEach
    void seedReplicaBlacklist() throws SQLException {
        try (Connection conn = DriverManager.getConnection(EXT_URL, "sa", "")) {
            exec(conn, "DROP TABLE IF EXISTS blacklist");
            exec(conn, "CREATE TABLE blacklist(sid BIGINT, number VARCHAR(32), type VARCHAR(32), createTime TIMESTAMP)");
            // BL_1 / BL_2各有两条记录：较新的那条 sid 更大、type 不同，用于验证取最新
            insert(conn, 1L, BL_1, "old-type", LocalDateTime.of(2024, 1, 1, 0, 0, 0));
            insert(conn, 2L, BL_2, "old-type", LocalDateTime.of(2024, 1, 1, 0, 0, 0));
            insert(conn, 101L, BL_1, "harass", LocalDateTime.of(2026, 6, 1, 12, 0, 0));
            insert(conn, 102L, BL_2, "refuse", LocalDateTime.of(2026, 6, 2, 12, 0, 0));
            insert(conn, 103L, BL_3, "harass", LocalDateTime.of(2026, 6, 3, 12, 0, 0));
            insert(conn, 104L, BL_4, "refuse", LocalDateTime.of(2026, 6, 4, 12, 0, 0));
            insert(conn, 105L, BL_5, "other", LocalDateTime.of(2026, 6, 5, 12, 0, 0));
        }
        jdbcTemplate.update("DELETE FROM dial_lead WHERE batch_no = ?", BATCH_NO);
    }

    @Test
    void importBlocksReplicaBlacklistNumbersWithOrWithoutPlus86Prefix() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");

        String rawText = NORMAL + ",正常客户,甲公司\n"
                + BL_1 + ",从库黑名单一,乙公司\n"
                + "+86" + BL_2 + ",从库黑名单二,丙公司";
        mockMvc.perform(post("/api/v1/dial/leads/import")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("batchNo", BATCH_NO, "rawText", rawText))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.batchNo").value(BATCH_NO))
                .andExpect(jsonPath("$.data.imported").value(1))
                .andExpect(jsonPath("$.data.blacklistBlocked").value(2))
                .andExpect(jsonPath("$.data.externalBlacklistBlocked").value(2))
                .andExpect(jsonPath("$.data.duplicateSkipped").value(0))
                .andExpect(jsonPath("$.data.invalidSkipped").value(0));

        assertThat(leadStatus(NORMAL)).isEqualTo("pending");
        assertThat(leadStatus(BL_1)).isEqualTo("blocked_blacklist");
        assertThat(leadStatus("+86" + BL_2)).isEqualTo("blocked_blacklist");

        // 从库命中的线索记录来源信息；正常号码不带这些字段
        Map<String, Object> blocked = leadVars(BL_1);
        assertThat(blocked).containsEntry("blacklistSource", "external")
                .containsEntry("blacklistSid", "101")
                .containsEntry("blacklistType", "harass");
        assertThat(blocked.get("company")).isEqualTo("乙公司");
        assertThat(leadVars(NORMAL)).doesNotContainKey("blacklistSource")
                .containsEntry("company", "甲公司")
                .containsEntry("name", "正常客户");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dial_lead WHERE batch_no = ? AND status = 'blocked_blacklist'", Integer.class, BATCH_NO))
                .isEqualTo(2);
    }

    @Test
    void findBlacklistedKeepsNewestRecordPerNumber() {
        Map<String, ExternalBlacklistService.ExternalBlacklistHit> hits =
                externalBlacklistService.findBlacklisted(List.of(BL_1, "+86" + BL_2, NORMAL, "123", "abc", "  "));

        assertThat(hits).containsOnlyKeys(BL_1, "+86" + BL_2);
        assertThat(hits.get(BL_1).sid()).isEqualTo("101");
        assertThat(hits.get(BL_1).type()).isEqualTo("harass");
        assertThat(hits.get(BL_1).number()).isEqualTo(BL_1);
        assertThat(hits.get(BL_1).createTime()).isEqualTo("2026-06-01 12:00:00");
        assertThat(hits.get("+86" + BL_2).sid()).isEqualTo("102");
        assertThat(hits.get("+86" + BL_2).type()).isEqualTo("refuse");
    }

    @Test
    void findBlacklistedBatchesAcrossChunkBoundaries() {
        // batchSize = 2：5 个号码分 3 批，且混入一个未命中号码在批边界上
        List<String> phones = List.of(BL_1, NORMAL, "+86" + BL_2, BL_3, BL_4, BL_5);
        Map<String, ExternalBlacklistService.ExternalBlacklistHit> hits =
                externalBlacklistService.findBlacklisted(phones);

        assertThat(hits).containsOnlyKeys(BL_1, "+86" + BL_2, BL_3, BL_4, BL_5);
        assertThat(hits.get(BL_3).sid()).isEqualTo("103");
        assertThat(hits.get(BL_4).sid()).isEqualTo("104");
        assertThat(hits.get(BL_5).sid()).isEqualTo("105");

        assertThat(externalBlacklistService.findBlacklisted(List.of())).isEmpty();
        assertThat(externalBlacklistService.findBlacklisted(null)).isEmpty();
    }

    @Test
    void quickDialRejectsReplicaBlacklistNumberWith422() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");

        // 本地黑名单未命中（上面的导入用例中 BL_1 仅计为从库拦截），此处只应由从库黑名单拦截
        mockMvc.perform(post("/api/v1/calls/live/quick-dial")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("phone", BL_3))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value("该号码命中从库黑名单，禁止发起外呼"));
    }

    @Test
    void taskStartBlocksPendingLeadsThatJoinedReplicaBlacklistLater() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");

        // 1. 导入时 BL_3 / BL_4 尚不在从库黑名单中，线索正常进入 pending
        try (Connection conn = DriverManager.getConnection(EXT_URL, "sa", "")) {
            exec(conn, "DELETE FROM blacklist WHERE number IN ('" + BL_3 + "', '" + BL_4 + "')");
        }

        MvcResult tasksRes = mockMvc.perform(get("/api/v1/dial/tasks").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        long scriptId = objectMapper.readTree(tasksRes.getResponse().getContentAsString())
                .path("data").path("scripts").get(0).path("id").asLong();

        String late1 = BL_3;
        String late2 = "+86" + BL_4;
        MvcResult createRes = mockMvc.perform(post("/api/v1/dial/tasks")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "从库黑名单后加入回归测试",
                                "scriptId", scriptId,
                                "concurrency", 2,
                                "maxRetry", 0,
                                "initialLeadsText", late1 + ",后加入黑名单一,乙公司\n" + late2 + ",后加入黑名单二,丙公司"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.importSummary.imported").value(2))
                .andExpect(jsonPath("$.data.importSummary.externalBlacklistBlocked").value(0))
                .andExpect(jsonPath("$.data.task.total").value(2))
                .andExpect(jsonPath("$.data.task.done").value(0))
                .andReturn();
        long taskId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("task").path("id").asLong();

        try {
            assertThat(taskLeadStatus(taskId, late1)).isEqualTo("pending");
            assertThat(taskLeadStatus(taskId, late2)).isEqualTo("pending");

            // 2. 两个号码随后被加入从库黑名单
            try (Connection conn = DriverManager.getConnection(EXT_URL, "sa", "")) {
                insert(conn, 103L, BL_3, "harass", LocalDateTime.of(2026, 6, 3, 12, 0, 0));
                insert(conn, 104L, BL_4, "refuse", LocalDateTime.of(2026, 6, 4, 12, 0, 0));
            }

            // 3. 启动任务：派发时被自动拦截，不发起任何外呼
            mockMvc.perform(post("/api/v1/dial/tasks/" + taskId + "/start").cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(2))
                    .andExpect(jsonPath("$.data.done").value(2));

            assertThat(taskLeadStatus(taskId, late1)).isEqualTo("blocked_blacklist");
            assertThat(taskLeadStatus(taskId, late2)).isEqualTo("blocked_blacklist");
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM dial_lead WHERE task_id = ? AND status IN ('pending', 'calling')", Integer.class, taskId))
                    .isZero();
            assertThat(jdbcTemplate.queryForObject(
                    "SELECT done_count FROM dial_task WHERE id = ?", Integer.class, taskId))
                    .isEqualTo(2);
        } finally {
            // 运行中的任务需先暂停才能删除
            mockMvc.perform(post("/api/v1/dial/tasks/" + taskId + "/pause").cookie(adminCookie))
                    .andExpect(status().isOk());
            mockMvc.perform(delete("/api/v1/dial/tasks/" + taskId).cookie(adminCookie))
                    .andExpect(status().isOk());
        }
    }

    private Cookie loginAs(String username, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk())
                .andReturn();
        Cookie cookie = res.getResponse().getCookie("AICALL_SESSION");
        assertThat(cookie).isNotNull();
        return cookie;
    }

    private String leadStatus(String phone) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM dial_lead WHERE batch_no = ? AND phone = ?", String.class, BATCH_NO, phone);
    }

    private String taskLeadStatus(long taskId, String phone) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM dial_lead WHERE task_id = ? AND phone = ?", String.class, taskId, phone);
    }

    private Map<String, Object> leadVars(String phone) throws Exception {
        String varsJson = jdbcTemplate.queryForObject(
                "SELECT vars_json FROM dial_lead WHERE batch_no = ? AND phone = ?", String.class, BATCH_NO, phone);
        return objectMapper.readValue(varsJson, Map.class);
    }

    private static void exec(Connection conn, String sql) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.executeUpdate();
        }
    }

    private static void insert(Connection conn, long sid, String number, String type, LocalDateTime createTime)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO blacklist(sid, number, type, createTime) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, sid);
            ps.setString(2, number);
            ps.setString(3, type);
            ps.setTimestamp(4, Timestamp.valueOf(createTime));
            ps.executeUpdate();
        }
    }
}
