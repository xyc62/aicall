package com.aicall;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 账号操作目录（allowedMenus）：仅平台超管可配置，后端接口按目录鉴权，角色变更时自动收敛。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_menu_perm_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class MenuPermissionTests {

    private static final String TENANT_CODE = "menupm";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // 各用例按 @Order 顺序执行并共享以下状态
    private static Long tenantId;
    private static Long limitedAdminId;
    private static Long secondAdminId;
    private static Long employeeId;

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

    private Cookie superCookie() throws Exception {
        return loginAndGetCookie("admin", "admin123456");
    }

    private JsonNode data(MvcResult res) throws Exception {
        return objectMapper.readTree(res.getResponse().getContentAsByteArray()).path("data");
    }

    private JsonNode createUser(Cookie cookie, String body) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return data(res);
    }

    private JsonNode updateUser(Cookie cookie, long id, String body) throws Exception {
        MvcResult res = mockMvc.perform(put("/api/v1/admin/users/" + id)
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andReturn();
        return data(res);
    }

    private JsonNode me(Cookie cookie) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/auth/me").cookie(cookie))
                .andExpect(status().isOk())
                .andReturn();
        return data(res);
    }

    private static List<String> toList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    private void assertUpdateStatus(Cookie cookie, long id, String body, int expected) throws Exception {
        mockMvc.perform(put("/api/v1/admin/users/" + id)
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is(expected));
    }

    @Test
    @Order(1)
    void superAdminLimitsTenantAdminMenusAndBackendEnforcesThem() throws Exception {
        Cookie superCookie = superCookie();

        // 准备独立企业（maxUsers 足够容纳本类全部账号）及其初始管理员 mp_admin
        MvcResult tenantRes = mockMvc.perform(post("/api/v1/admin/tenants")
                        .cookie(superCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "code": "%s",
                                  "name": "目录权限测试企业",
                                  "contactName": "王总",
                                  "maxUsers": 20,
                                  "maxConcurrency": 5,
                                  "adminUsername": "mp_admin",
                                  "adminDisplayName": "受限管理员",
                                  "adminPassword": "password123"
                                }
                                """.formatted(TENANT_CODE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value(TENANT_CODE))
                .andReturn();
        tenantId = data(tenantRes).path("id").asLong();
        assertThat(tenantId).isGreaterThan(1L);

        // 初始管理员默认未限制
        mockMvc.perform(get("/api/v1/admin/users").cookie(superCookie).param("tenantId", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].username").value("mp_admin"))
                .andExpect(jsonPath("$.data[0].allowedMenus").value(org.hamcrest.Matchers.nullValue()));

        Cookie initialAdmin = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        JsonNode initialMe = me(initialAdmin);
        assertThat(initialMe.path("allowedMenus").isNull()).isTrue();
        assertThat(toList(initialMe.path("modules"))).containsExactly("workbench", "crm", "admin");
        limitedAdminId = initialMe.path("id").asLong();

        // 第二名管理员：保持未限制，供后续「非超管越权配置」与「降级」用例使用
        secondAdminId = createUser(superCookie, """
                {"tenantId": %d, "username": "mp_admin2", "displayName": "第二名管理员",
                 "password": "password123", "role": "TENANT_ADMIN"}
                """.formatted(tenantId)).path("id").asLong();
        employeeId = createUser(superCookie, """
                {"tenantId": %d, "username": "mp_emp", "displayName": "普通坐席",
                 "password": "password123", "role": "EMPLOYEE"}
                """.formatted(tenantId)).path("id").asLong();

        // 超管为 mp_admin 配置目录：/admin/lines + /bot/botview
        JsonNode updated = updateUser(superCookie, limitedAdminId, """
                {"allowedMenus": ["/bot/botview", "/admin/lines"]}
                """);
        assertThat(toList(updated.path("allowedMenus")))
                .containsExactly("/bot/botview", "/admin/lines");

        Cookie limited = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        JsonNode me = me(limited);
        assertThat(toList(me.path("allowedMenus"))).containsExactly("/bot/botview", "/admin/lines");
        assertThat(toList(me.path("modules"))).containsExactly("workbench", "admin");

        // 已授权目录：/admin/lines 可访问；GET /admin/users 因线路页需读取坐席列表而放行
        mockMvc.perform(get("/api/v1/admin/lines").cookie(limited)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/users").cookie(limited)).andExpect(status().isOk());

        // 未授权目录：/admin/users 的写操作与 /admin/voices 被拒
        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(limited)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"mp_hack\",\"password\":\"123456\",\"role\":\"EMPLOYEE\"}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/admin/voices").cookie(limited)).andExpect(status().isForbidden());
    }

    @Test
    @Order(2)
    void menuValidationRejectsOutOfScopeAndEmptyLists() throws Exception {
        Cookie superCookie = superCookie();

        // 合法：EMPLOYEE 仅工作台/CRM 目录
        assertUpdateStatus(superCookie, employeeId,
                "{\"allowedMenus\": [\"/mymain/main\", \"/crm/mycustomer\"]}", 200);
        assertThat(toList(me(loginAndGetCookie("mp_emp@" + TENANT_CODE, "password123")).path("allowedMenus")))
                .containsExactly("/mymain/main", "/crm/mycustomer");

        // 非法：EMPLOYEE 不得拥有管理目录
        assertUpdateStatus(superCookie, employeeId, "{\"allowedMenus\": [\"/admin/users\"]}", 422);
        // 非法：TENANT_ADMIN 不得拥有平台级目录
        assertUpdateStatus(superCookie, secondAdminId, "{\"allowedMenus\": [\"/admin/tenants\"]}", 422);
        // 非法：空列表
        assertUpdateStatus(superCookie, employeeId, "{\"allowedMenus\": []}", 422);

        // 校验失败不应落库
        MvcResult listRes = mockMvc.perform(get("/api/v1/admin/users").cookie(superCookie)
                        .param("tenantId", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode employee = null;
        for (JsonNode node : data(listRes)) {
            if (node.path("id").asLong() == employeeId) {
                employee = node;
                break;
            }
        }
        assertThat(employee).as("用户列表应包含该账号").isNotNull();
        assertThat(toList(employee.path("allowedMenus")))
                .containsExactly("/mymain/main", "/crm/mycustomer");
    }

    @Test
    @Order(3)
    void tenantAdminCannotConfigureMenusForSelfOrSubordinates() throws Exception {
        Cookie secondAdmin = loginAndGetCookie("mp_admin2@" + TENANT_CODE, "password123");

        // 修改自己的目录 / 重置自己的目录
        assertUpdateStatus(secondAdmin, secondAdminId,
                "{\"allowedMenus\": [\"/admin/users\"]}", 403);
        assertUpdateStatus(secondAdmin, secondAdminId, "{\"resetAllowedMenus\": true}", 403);
        // 修改下属的目录 / 重置下属的目录
        assertUpdateStatus(secondAdmin, employeeId,
                "{\"allowedMenus\": [\"/mymain/main\"]}", 403);
        assertUpdateStatus(secondAdmin, employeeId, "{\"resetAllowedMenus\": true}", 403);
        // 创建账号时携带目录同样被拒
        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(secondAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"mp_sub\",\"password\":\"123456\",\"role\":\"EMPLOYEE\","
                                + "\"allowedMenus\":[\"/admin/users\"]}"))
                .andExpect(status().isForbidden());

        // 不带目录字段的普通更新仍然允许，且不改动既有目录
        JsonNode touched = updateUser(secondAdmin, employeeId, "{\"displayName\": \"普通坐席-改名\"}");
        assertThat(toList(touched.path("allowedMenus"))).containsExactly("/mymain/main", "/crm/mycustomer");
    }

    @Test
    @Order(4)
    void superAdminResetRestoresDefaultAccess() throws Exception {
        Cookie superCookie = superCookie();

        // 受限管理员此时仍访问不了 /admin/voices
        mockMvc.perform(get("/api/v1/admin/voices")
                        .cookie(loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123")))
                .andExpect(status().isForbidden());

        JsonNode reset = updateUser(superCookie, limitedAdminId, "{\"resetAllowedMenus\": true}");
        assertThat(reset.path("allowedMenus").isNull()).isTrue();

        // 同一会话立即恢复默认（未限制）访问
        Cookie limited = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        mockMvc.perform(get("/api/v1/admin/voices").cookie(limited)).andExpect(status().isOk());
        JsonNode me = me(limited);
        assertThat(me.path("allowedMenus").isNull()).isTrue();
        assertThat(toList(me.path("modules"))).containsExactly("workbench", "crm", "admin");
    }

    @Test
    @Order(5)
    void demotingTenantAdminDropsAdminMenusButKeepsOthers() throws Exception {
        Cookie superCookie = superCookie();

        // 先显式配置：含管理目录 + 工作台目录
        updateUser(superCookie, limitedAdminId,
                "{\"allowedMenus\": [\"/admin/users\", \"/admin/voices\", \"/bot/botview\"]}");

        // 降级为 EMPLOYEE 且未显式传目录：/admin/* 自动剔除，/bot/botview 保留
        JsonNode demoted = updateUser(superCookie, limitedAdminId, "{\"role\": \"EMPLOYEE\"}");
        assertThat(demoted.path("role").asText()).isEqualTo("EMPLOYEE");
        assertThat(toList(demoted.path("allowedMenus"))).containsExactly("/bot/botview");

        MvcResult listRes = mockMvc.perform(get("/api/v1/admin/users").cookie(superCookie)
                        .param("tenantId", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode demotedRow = null;
        for (JsonNode node : data(listRes)) {
            if (node.path("id").asLong() == limitedAdminId) {
                demotedRow = node;
                break;
            }
        }
        assertThat(demotedRow).as("用户列表应包含该账号").isNotNull();
        assertThat(toList(demotedRow.path("allowedMenus"))).containsExactly("/bot/botview");

        Cookie demotedCookie = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        JsonNode me = me(demotedCookie);
        assertThat(toList(me.path("allowedMenus"))).containsExactly("/bot/botview");
        assertThat(toList(me.path("modules"))).containsExactly("workbench");

        // 已非管理员：管理接口整体不可访问
        mockMvc.perform(get("/api/v1/admin/lines").cookie(demotedCookie)).andExpect(status().isForbidden());
    }

    @Test
    @Order(6)
    void matrixParametersCannotBypassMenuCheck() throws Exception {
        Cookie superCookie = superCookie();

        // 恢复为管理员，目录仅含 /admin/users（不含 /admin/voices）
        updateUser(superCookie, limitedAdminId,
                "{\"role\": \"TENANT_ADMIN\", \"allowedMenus\": [\"/admin/users\"]}");
        Cookie limited = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        assertThat(toList(me(limited).path("allowedMenus"))).containsExactly("/admin/users");

        // 基线：正常路径被拒
        mockMvc.perform(get("/api/v1/admin/voices").cookie(limited)).andExpect(status().isForbidden());

        // 矩阵参数（Spring 路由仍命中 voices 处理器）不得绕过目录鉴权
        mockMvc.perform(get("/api/v1/admin/voices;x=1").cookie(limited)).andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/admin/voices/1;x=1").cookie(limited)).andExpect(status().isForbidden());
        // 已授权目录不受矩阵参数剥离的影响
        mockMvc.perform(get("/api/v1/admin/users;x=1").cookie(limited)).andExpect(status().isOk());
    }

    @Test
    @Order(7)
    void restrictedTenantAdminCannotCreateUnlimitedPuppetAccounts() throws Exception {
        Cookie superCookie = superCookie();
        updateUser(superCookie, limitedAdminId,
                "{\"allowedMenus\": [\"/admin/users\", \"/bot/botview\"]}");
        Cookie limited = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        List<String> actorMenus = toList(me(limited).path("allowedMenus"));
        assertThat(actorMenus).containsExactly("/admin/users", "/bot/botview");

        // 新管理员：不传目录 → 继承创建者目录交集，而非未限制（null）
        JsonNode newAdmin = createUser(limited, """
                {"username": "mp_sub_admin", "displayName": "子管理员",
                 "password": "password123", "role": "TENANT_ADMIN"}
                """);
        assertThat(newAdmin.path("allowedMenus").isArray()).isTrue();
        assertThat(toList(newAdmin.path("allowedMenus"))).containsExactlyElementsOf(actorMenus);

        // 新坐席：同样继承交集
        JsonNode newEmployee = createUser(limited, """
                {"username": "mp_sub_emp", "displayName": "子坐席",
                 "password": "password123", "role": "EMPLOYEE"}
                """);
        assertThat(newEmployee.path("allowedMenus").isArray()).isTrue();
        assertThat(toList(newEmployee.path("allowedMenus"))).containsExactly("/bot/botview");

        // 数据库中确实落库（非仅响应体），且新账号的 modules 不超过创建者
        JsonNode subMe = me(loginAndGetCookie("mp_sub_admin@" + TENANT_CODE, "password123"));
        assertThat(toList(subMe.path("allowedMenus"))).containsExactlyElementsOf(actorMenus);
        assertThat(toList(subMe.path("modules"))).containsExactly("workbench", "admin");

        // 创建者目录与新账号角色无交集时（仅 /admin/users 的管理员创建坐席）→ 422 阻断，不落库
        updateUser(superCookie, limitedAdminId, "{\"allowedMenus\": [\"/admin/users\"]}");
        Cookie linesOnly = loginAndGetCookie("mp_admin@" + TENANT_CODE, "password123");
        mockMvc.perform(post("/api/v1/admin/users")
                        .cookie(linesOnly)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"mp_sub_none\",\"password\":\"123456\",\"role\":\"EMPLOYEE\"}"))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/admin/users").cookie(superCookie)
                        .param("tenantId", String.valueOf(tenantId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.username == 'mp_sub_none')]").isEmpty());
    }
}
