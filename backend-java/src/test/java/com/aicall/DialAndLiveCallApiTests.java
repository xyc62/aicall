package com.aicall;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_dial_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999"
})
class DialAndLiveCallApiTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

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

    @Test
    void leadImportDedupBlacklistAndTaskCrudWorkWithRbac() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");
        Cookie empCookie = loginAs("zhangsan", "123456");

        // 1. Seeded tasks and options load cleanly
        MvcResult tasksRes = mockMvc.perform(get("/api/v1/dial/tasks").cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tasks.length()").value(2))
                .andReturn();
        long scriptId = objectMapper.readTree(tasksRes.getResponse().getContentAsString())
                .path("data").path("scripts").get(0).path("id").asLong();

        // 2. Create a task + import leads (1 valid, 1 duplicate, 1 seeded blacklist 13900139000)
        MvcResult createRes = mockMvc.perform(post("/api/v1/dial/tasks")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "name", "S3回归测试外呼任务",
                                "scriptId", scriptId,
                                "concurrency", 2,
                                "initialLeadsText", "13800138777,测试甲,杭州\n13800138777,重复甲,杭州\n13900139000,黑名单样本,风控"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.importSummary.imported").value(1))
                .andExpect(jsonPath("$.data.importSummary.duplicateSkipped").value(1))
                .andExpect(jsonPath("$.data.importSummary.blacklistBlocked").value(1))
                .andReturn();
        long taskId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("task").path("id").asLong();

        // 3. Employee cannot delete admin's task, cannot see admin's leads, and cannot import unbound leads
        mockMvc.perform(delete("/api/v1/dial/tasks/" + taskId).cookie(empCookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/dial/leads").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.leads.length()").value(0));
        mockMvc.perform(get("/api/v1/dial/leads?taskId=" + taskId).cookie(empCookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/dial/leads/import")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("rawText", "13800138999,李四,杭州"))))
                .andExpect(status().isUnprocessableEntity());

        // 4. Starting task when runtime is offline aborts cleanly: pauses task & does not inflate doneCount beyond blacklisted lead
        mockMvc.perform(post("/api/v1/dial/tasks/" + taskId + "/start").cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("paused"))
                .andExpect(jsonPath("$.data.done").value(1));

        // 5. Quick dial against blacklisted phone is rejected with 422
        mockMvc.perform(post("/api/v1/calls/live/quick-dial")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("phone", "13900139000"))))
                .andExpect(status().isUnprocessableEntity());

        // 6. Live calls snapshot endpoint succeeds and isolates non-admin waitCount
        mockMvc.perform(get("/api/v1/calls/live").cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overview.waitCount").isNumber());
        mockMvc.perform(get("/api/v1/calls/live").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overview.waitCount").value(0));

        // 7. Admin cleans up created task
        mockMvc.perform(delete("/api/v1/dial/tasks/" + taskId).cookie(adminCookie))
                .andExpect(status().isOk());
    }
}
