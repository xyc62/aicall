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
        "spring.datasource.url=jdbc:h2:mem:aicall_mt_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class MultiTenantRbacTests {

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
        Cookie cookie = res.getResponse().getCookie("AICALL_SESSION");
        assertThat(cookie).isNotNull();
        return cookie;
    }

    @Test
    void fullMultiTenantIsolationQuotaLineAssignAndSuspendFlow() throws Exception {
        Cookie superCookie = loginAndGetCookie("admin", "admin123456");

        // 1. SUPER_ADMIN creates a new tenant with maxUsers=2 and an initial TENANT_ADMIN
        MvcResult createTenantRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .cookie(superCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "xingchen",
                                  "name": "星辰科技",
                                  "contactName": "李总",
                                  "maxUsers": 2,
                                  "maxConcurrency": 5,
                                  "adminUsername": "xc_admin",
                                  "adminDisplayName": "星辰管理员",
                                  "adminPassword": "password123"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("xingchen"))
                .andExpect(jsonPath("$.data.userCount").value(1))
                .andReturn();
        long tenantId = objectMapper.readTree(createTenantRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();
        assertThat(tenantId).isGreaterThan(1L);

        // 2. TENANT_ADMIN logs in and checks /auth/me
        Cookie tenantAdminCookie = loginAndGetCookie("xc_admin", "password123");
        mockMvc.perform(get("/api/v1/auth/me").cookie(tenantAdminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantId))
                .andExpect(jsonPath("$.data.tenantName").value("星辰科技"))
                .andExpect(jsonPath("$.data.isAdmin").value(true))
                .andExpect(jsonPath("$.data.isSuperAdmin").value(false))
                .andExpect(jsonPath("$.data.isTenantAdmin").value(true));

        // 3. TENANT_ADMIN is blocked from platform-level endpoints (AI engine / Chitu / tenants / keywords / monitor)
        mockMvc.perform(get("/api/v1/admin/configs").cookie(tenantAdminCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/tenants").cookie(tenantAdminCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/dialogue-keywords").cookie(tenantAdminCookie)).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/monitor/overview").cookie(tenantAdminCookie)).andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/admin/lines")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"越权线路\",\"dialMode\":\"sim\"}"))
                .andExpect(status().isForbidden());

        // 4. TENANT_ADMIN only sees own tenant's users (not default tenant's admin/zhangsan)
        MvcResult tenantUsersRes = mockMvc.perform(get("/api/v1/admin/users").cookie(tenantAdminCookie))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode tenantUsers = objectMapper.readTree(tenantUsersRes.getResponse().getContentAsString()).path("data");
        assertThat(tenantUsers.size()).isEqualTo(1);
        assertThat(tenantUsers.get(0).path("username").asText()).isEqualTo("xc_admin");

        // 5. TENANT_ADMIN cannot grant SUPER_ADMIN or hijack another tenant's Chitu seatNumber
        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xc_evil\",\"password\":\"123456\",\"role\":\"SUPER_ADMIN\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xc_emp1\",\"password\":\"123456\",\"role\":\"EMPLOYEE\",\"seatNumber\":\"10004_1001\"}"))
                .andExpect(status().isConflict());

        // 6. TENANT_ADMIN creates an employee within quota (2/2), then 3rd user is rejected by maxUsers=2
        MvcResult empRes = mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xc_emp1\",\"displayName\":\"星辰坐席1\",\"password\":\"123456\",\"role\":\"EMPLOYEE\",\"seatNumber\":\"20001_1001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantId))
                .andReturn();
        long empId = objectMapper.readTree(empRes.getResponse().getContentAsString()).path("data").path("id").asLong();

        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xc_emp2\",\"password\":\"123456\",\"role\":\"EMPLOYEE\"}"))
                .andExpect(status().isUnprocessableEntity());

        // 7. SUPER_ADMIN provisions a line to tenant xingchen; TENANT_ADMIN binds it to xc_emp1, cannot touch tenant 1 line
        MvcResult lineRes = mockMvc.perform(post("/api/v1/admin/lines")
                        .cookie(superCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenantId\":" + tenantId + ",\"name\":\"星辰专属赤兔线\",\"dialMode\":\"chitu_ws\",\"wsExt\":\"20001_1001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantId))
                .andReturn();
        long tenantLineId = objectMapper.readTree(lineRes.getResponse().getContentAsString()).path("data").path("id").asLong();

        mockMvc.perform(put("/api/v1/admin/lines/" + tenantLineId)
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"ignored\",\"ownerUserId\":" + empId + ",\"voiceCode\":\"xiaoyun\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ownerUserId").value(empId))
                .andExpect(jsonPath("$.data.name").value("星辰专属赤兔线"));

        mockMvc.perform(put("/api/v1/admin/lines/1")
                        .cookie(tenantAdminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"hack\",\"ownerUserId\":null}"))
                .andExpect(status().isForbidden());

        // 7.5 SUPER_ADMIN can switch view into tenant xingchen via X-Tenant-Id header; TENANT_ADMIN forging X-Tenant-Id=1 is ignored
        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(superCookie)
                        .header("X-Tenant-Id", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantId))
                .andExpect(jsonPath("$.data.tenantName").value("星辰科技"))
                .andExpect(jsonPath("$.data.isSuperAdmin").value(true));

        MvcResult switchedGroupsRes = mockMvc.perform(get("/api/v1/bot/groups")
                        .cookie(superCookie)
                        .header("X-Tenant-Id", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode switchedGroups = objectMapper.readTree(switchedGroupsRes.getResponse().getContentAsByteArray()).path("data");
        assertThat(switchedGroups.size()).isEqualTo(1);
        assertThat(switchedGroups.get(0).path("name").asText()).isEqualTo("默认分组");

        // TENANT_ADMIN forging X-Tenant-Id: 1 MUST be ignored (remains bound to own tenantId)
        mockMvc.perform(get("/api/v1/auth/me")
                        .cookie(tenantAdminCookie)
                        .header("X-Tenant-Id", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.tenantId").value(tenantId));

        // 8. SUPER_ADMIN suspends tenant -> existing session & new login are immediately blocked with 403
        mockMvc.perform(put("/api/v1/admin/tenants/" + tenantId)
                        .cookie(superCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"suspended\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("suspended"));

        mockMvc.perform(get("/api/v1/auth/me").cookie(tenantAdminCookie))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"xc_admin\",\"password\":\"password123\"}"))
                .andExpect(status().isForbidden());

        // 9. Creating a tenant without code auto-generates a unique ent_xxxxxx code
        MvcResult autoCodeRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .cookie(superCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"自动编码测试企业\",\"expireAt\":\"2099-12-31\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String autoCode = objectMapper.readTree(autoCodeRes.getResponse().getContentAsByteArray())
                .path("data").path("code").asText();
        assertThat(autoCode).matches("^ent_[a-z0-9]{6,}$");
    }
}
