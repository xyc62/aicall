package com.aicall;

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

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class SecurityAndAdminApiTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    private Cookie loginAndGetCookie(String username, String password) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        // Verify token is NOT leaked in JSON body
        String body = res.getResponse().getContentAsString();
        assertThat(body).doesNotContain("\"token\"");
        Cookie cookie = res.getResponse().getCookie("AICALL_SESSION");
        assertThat(cookie).isNotNull();
        assertThat(cookie.isHttpOnly()).isTrue();
        return cookie;
    }

    @Test
    void rbacBlocksEmployeeAndLogoutRevokesSession() throws Exception {
        Cookie empCookie = loginAndGetCookie("zhangsan", "123456");

        mockMvc.perform(get("/api/v1/auth/me").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.isAdmin").value(false));

        mockMvc.perform(get("/api/v1/admin/users").cookie(empCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/configs").cookie(empCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/lines").cookie(empCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/voices").cookie(empCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/monitor/overview").cookie(empCookie)).andExpect(status().isForbidden());

        // Logout bumps tokenVersion -> old cookie must immediately return 401
        mockMvc.perform(post("/api/v1/auth/logout").cookie(empCookie))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/auth/me").cookie(empCookie))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void configSecretsMaskedAndProbeBlocksExfiltrationAndSsrf() throws Exception {
        Cookie adminCookie = loginAndGetCookie("admin", "admin123456");
        String secret = "sk-live-secret-987654321";

        mockMvc.perform(put("/api/v1/admin/configs/llm")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"apiKey\":\"" + secret + "\",\"model\":\"deepseek-chat\",\"baseUrl\":\"https://api.deepseek.com/v1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.apiKey").value("********"));

        MvcResult getRes = mockMvc.perform(get("/api/v1/admin/configs/llm").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(getRes.getResponse().getContentAsString()).doesNotContain(secret);

        // Changing baseUrl while sending ******** sentinel MUST be rejected (prevents secret exfiltration!)
        mockMvc.perform(post("/api/v1/admin/health/llm")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"baseUrl\":\"https://attacker.example/v1\",\"apiKey\":\"********\",\"model\":\"x\"}"))
                .andExpect(status().isUnprocessableEntity());

        // Metadata SSRF host MUST be rejected
        mockMvc.perform(post("/api/v1/admin/health/bge")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"url\":\"http://169.254.169.254/latest/meta-data\"}"))
                .andExpect(status().isUnprocessableEntity());

        // Internal bootstrap with valid token decrypts for voice-runtime
        mockMvc.perform(get("/internal/v1/bootstrap")
                        .header("X-Internal-Token", "aicall-internal-dev-token-32bytes-placeholder"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configs.llm.apiKey").value(secret));
    }

    @Test
    void lineOwnerCanBeClearedToNullAndAdminCannotDeleteSelf() throws Exception {
        Cookie adminCookie = loginAndGetCookie("admin", "admin123456");

        // Unbind ownerUserId -> null on line 1
        mockMvc.perform(put("/api/v1/admin/lines/1")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"华东外呼主线-01\",\"enabled\":true,\"mediaTransport\":\"rtp\",\"sipServer\":\"192.168.1.100\",\"sipPort\":5060,\"username\":\"8001\",\"password\":\"********\",\"ownerUserId\":null,\"voiceCode\":\"xiaoyun\",\"concurrencyLimit\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerUserId").isEmpty());

        // Verify persisted null in DB via GET
        MvcResult linesRes = mockMvc.perform(get("/api/v1/admin/lines").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode line1 = objectMapper.readTree(linesRes.getResponse().getContentAsString()).path("data").get(0);
        assertThat(line1.path("ownerUserId").isNull()).isTrue();

        // Admin cannot delete self
        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        long adminId = objectMapper.readTree(meRes.getResponse().getContentAsString()).path("data").path("id").asLong();
        mockMvc.perform(delete("/api/v1/admin/users/" + adminId).cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void adminShieldAndBlacklistCrudEnforcesRbac() throws Exception {
        Cookie empCookie = loginAndGetCookie("zhangsan", "123456");
        Cookie adminCookie = loginAndGetCookie("admin", "admin123456");

        // Employee can read shield/blacklist but cannot hit admin write endpoints
        mockMvc.perform(get("/api/v1/shield").cookie(empCookie)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/blacklist").cookie(empCookie)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/blacklist")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phones\":\"13511112222\",\"isGlobal\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/shield/categories")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"越权测试\",\"words\":[\"测试\"]}"))
                .andExpect(status().isForbidden());

        // Admin can create system shield category & batch blacklist phones
        mockMvc.perform(post("/api/v1/admin/shield/categories")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"同行探测拦截\",\"summary\":\"拦截同行录音\",\"joinGlobalPool\":true,\"matchValidDays\":60,\"words\":[\"同行测试\",\"竞品调研\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("同行探测拦截"));

        mockMvc.perform(post("/api/v1/admin/blacklist")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phones\":\"13511112222,13511113333\",\"reason\":\"骚扰投诉\",\"isGlobal\":true,\"validDays\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.addedCount").value(2));
    }

    @Test
    void cloneVoiceCreateApproveAndEmployeeIsolation() throws Exception {
        Cookie adminCookie = loginAndGetCookie("admin", "admin123456");
        Cookie empCookie = loginAndGetCookie("zhangsan", "123456");

        // 1. Admin creates a clone voice by binding an existing providerVoiceId with autoApprove=true
        String createdJson = mockMvc.perform(post("/api/v1/admin/voices")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"zhangsan\",\"displayName\":\"林老师专属复刻\",\"providerEngine\":\"qianwen\",\"source\":\"provider_id\",\"providerVoiceId\":\"cosyvoice-v2-lin-001\",\"autoApprove\":true,\"note\":\"测试复刻\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.voice.displayName").value("林老师专属复刻"))
                .andExpect(jsonPath("$.data.voice.status").value("approved"))
                .andExpect(jsonPath("$.data.voice.providerStatus").value("ready"))
                .andExpect(jsonPath("$.data.voiceCode").value("cosyvoice-v2-lin-001"))
                .andReturn().getResponse().getContentAsString();
        long createdId = objectMapper.readTree(createdJson).path("data").path("voice").path("id").asLong();

        // 2. Approved clone voice appears in /api/v1/bot/voices with friendly displayName
        mockMvc.perform(get("/api/v1/bot/voices").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.voiceCode=='cosyvoice-v2-lin-001')].displayName").value("林老师专属复刻"));

        // 3. Employee submits via /api/v1/bot/voices: cannot self-approve or impersonate admin
        String empVoiceJson = mockMvc.perform(post("/api/v1/bot/voices")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"displayName\":\"员工自传音色\",\"providerEngine\":\"qianwen\",\"source\":\"provider_id\",\"providerVoiceId\":\"cosyvoice-v2-emp-002\",\"autoApprove\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.voice.username").value("zhangsan"))
                .andExpect(jsonPath("$.data.voice.status").value("pending"))
                .andReturn().getResponse().getContentAsString();
        long empVoiceId = objectMapper.readTree(empVoiceJson).path("data").path("voice").path("id").asLong();

        // 4. Employee cannot delete voices via admin API; admin can clean up both
        mockMvc.perform(delete("/api/v1/admin/voices/" + createdId).cookie(empCookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/admin/voices/" + createdId).cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted").value(true));
        mockMvc.perform(delete("/api/v1/admin/voices/" + empVoiceId).cookie(adminCookie))
                .andExpect(status().isOk());
    }
}
