package com.aicall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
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

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_push_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999"
})
class PushIntegrationApiTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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
    void perUserIsolationSecretsMaskingAndReverseCallbackWork() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");
        Cookie empCookie = loginAs("zhangsan", "123456");

        // 1. Admin saves push settings + assign settings (valid quantifier a{2,5} works, ReDoS blocked)
        mockMvc.perform(put("/api/v1/integrations/push")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "llmCustomRule", "(a+)+$"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        mockMvc.perform(put("/api/v1/integrations/push")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "intentGrades", List.of("A类(较强)"),
                                "llmGrades", List.of("A", "高"),
                                "llmCustomRule", "优秀,a{2,5}",
                                "assignEnabled", true,
                                "assignTarget", "call_and_crm",
                                "assignOnlineOnly", true,
                                "assignUnreadStop", true,
                                "assignUnreadLimit", 30,
                                "assignForceConcurrent", true,
                                "assignForceConcurrentPer", 15
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.assignEnabled").value(true))
                .andExpect(jsonPath("$.data.values.assignUnreadLimit").value(30));

        // 2. Employee should still see default (isolated from admin)
        MvcResult empGet = mockMvc.perform(get("/api/v1/integrations").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.push.values.assignEnabled").value(false))
                .andReturn();
        String empValidToken = objectMapper.readTree(empGet.getResponse().getContentAsString())
                .path("data").path("validPhoneToken").asText();

        // 3. WeCom validation & two-step secret-exfil guard on corpId change
        mockMvc.perform(put("/api/v1/integrations/wecom")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "corpId", "ww123456",
                                "corpSecret", "sec_abc_123",
                                "agentId", "",
                                "selectedMembers", List.of(Map.of("userId", "u1", "name", "张三"))
                        ))))
                .andExpect(status().isUnprocessableEntity());

        mockMvc.perform(put("/api/v1/integrations/wecom")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "corpId", "ww123456",
                                "corpSecret", "sec_abc_123",
                                "agentId", "",
                                "selectedMembers", List.of(
                                        Map.of("userId", "u1", "name", "张三"),
                                        Map.of("userId", "u2", "name", "李四")
                                )
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.corpSecret").value("********"));

        // Attempting to change corpId via PUT while reusing masked secret -> 422
        mockMvc.perform(put("/api/v1/integrations/wecom")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "enabled", true,
                                "corpId", "ww999999",
                                "corpSecret", "********"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        // 4. SSRF protection blocks localhost, trailing dot localhost., userinfo, metadata
        for (String badUrl : List.of(
                "http://127.0.0.1:8080/internal/v1/bootstrap",
                "http://localhost.:8080/api",
                "http://user:pass@hooks.example.com/hook",
                "http://169.254.169.254/latest/meta-data"
        )) {
            mockMvc.perform(put("/api/v1/integrations/webhook")
                            .cookie(adminCookie)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("callFinishUrl", badUrl))))
                    .andExpect(status().isUnprocessableEntity());
        }

        // 5. Save valid external webhook + signingSecret, test two-step PUT & testWebhook exfil guards
        MvcResult whRes = mockMvc.perform(put("/api/v1/integrations/webhook")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "pushScope", "all",
                                "callFinishUrl", "https://hooks.example.com/aicall/finish",
                                "signingSecret", "whsec_super_secret"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.values.signingSecret").value("********"))
                .andReturn();

        JsonNode whNode = objectMapper.readTree(whRes.getResponse().getContentAsString());
        String validToken = whNode.path("data").path("validPhoneToken").asText();
        assertThat(validToken).matches("^[a-f0-9]{32}$");

        // Two-step PUT bypass blocked when URL changes with masked signingSecret
        mockMvc.perform(put("/api/v1/integrations/webhook")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "callFinishUrl", "https://attacker.example.com/steal",
                                "signingSecret", "********"
                        ))))
                .andExpect(status().isUnprocessableEntity());

        // 6. Reverse callback IDOR guard: employee token cannot mark admin's call_record
        Long adminId = jdbcTemplate.queryForObject("SELECT id FROM sys_user WHERE username = 'admin'", Long.class);
        jdbcTemplate.update(
                "INSERT INTO call_record (tenant_id, call_uuid, owner_user_id, phone, marked_valid) VALUES (1, 'uuid-admin-only', ?, '13899990000', 0)",
                adminId
        );

        mockMvc.perform(post("/api/v1/open/valid-phone/" + empValidToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("callUuid", "uuid-admin-only"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matchedCount").value(0));

        // Admin token CAN mark admin's call_record
        mockMvc.perform(post("/api/v1/open/valid-phone/" + validToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("callUuid", "uuid-admin-only"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.matchedCount").value(1));

        // 7. Token rotation revokes old token
        MvcResult rotRes = mockMvc.perform(post("/api/v1/integrations/valid-phone-token/rotate")
                        .cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        String newToken = objectMapper.readTree(rotRes.getResponse().getContentAsString())
                .path("data").path("validPhoneToken").asText();
        assertThat(newToken).isNotEqualTo(validToken);

        mockMvc.perform(post("/api/v1/open/valid-phone/" + validToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("phone", "13899990000"))))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/v1/open/valid-phone/" + newToken)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("phone", "13899990000"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.errorCode").value(0));
    }
}
