package com.aicall;

import com.aicall.module.admin.service.DialogueKeywordService;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.entity.BotScriptRevision;
import com.aicall.module.bot.service.ScriptGraphCompiler;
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
import org.springframework.test.web.servlet.ResultActions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The system keyword library: seeded once, editable by the platform super admin under its own rules, read by
 *  everyone who configures branches, and passed through to the runtime as the branches saved it. */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_keyword_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999",
        "aicall.voice-runtime.timeout-ms=300"
})
class SystemKeywordTests {
    private static final String INTERNAL_TOKEN_VALUE = "aicall-internal-dev-token-32bytes-placeholder";
    private static final String LIBRARY_PATH = "/api/v1/admin/dialogue-keywords";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ScriptGraphCompiler compiler;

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

    private JsonNode data(ResultActions actions) throws Exception {
        MvcResult res = actions.andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private JsonNode getLibrary(Cookie cookie) throws Exception {
        return data(mockMvc.perform(get(LIBRARY_PATH).cookie(cookie)));
    }

    private ResultActions putLibrary(Cookie cookie, Object body) throws Exception {
        return mockMvc.perform(put(LIBRARY_PATH).cookie(cookie)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    @Test
    void libraryIsSeededAndShippedToTheRuntime() throws Exception {
        JsonNode library = data(mockMvc.perform(get("/api/v1/bot/system-keywords").cookie(loginAs("zhangsan", "123456"))));

        assertThat(library.path("enabled").asBoolean()).isTrue();
        assertThat(library.path("accept").size()).isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("accept").size());
        assertThat(library.path("accept").toString()).contains("是的").contains("可以");
        assertThat(library.path("deny").toString()).contains("不是").contains("不方便");
        assertThat(library.path("refuse").toString()).contains("不需要");

        // The infra snapshot is what the runtime reads engine_configs["dialogue"] from
        mockMvc.perform(get("/internal/v1/bootstrap").header("X-Internal-Token", INTERNAL_TOKEN_VALUE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.configs.dialogue.enabled").value(true))
                .andExpect(jsonPath("$.data.configs.dialogue.deny[0]").value("不是"))
                .andExpect(jsonPath("$.data.configs.dialogue.refuse[0]").value("不需要"));
    }

    @Test
    void adminSavesAndEveryReaderSeesTheSameWords() throws Exception {
        Cookie admin = loginAs("admin", "admin123456");
        JsonNode before = getLibrary(admin);
        assertThat(before.path("impact").path("scriptCount").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(before.path("impact").path("inheritingBranches").asInt()).isGreaterThan(0);
        assertThat(before.path("defaults").path("accept").size())
                .isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("accept").size());
        assertThat(before.path("notes").isArray()).isTrue();

        // A list and a comma-separated line are both accepted; a repeated word is kept once
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", true);
        body.put("accept", List.of("是的", "可以啊", "可以啊"));
        body.put("deny", "不是，没有");
        body.put("refuse", words(before.path("refuse")));
        try {
            JsonNode saved = data(putLibrary(admin, body));
            assertThat(words(saved.path("accept"))).containsExactly("是的", "可以啊");
            assertThat(words(saved.path("deny"))).containsExactly("不是", "没有");
            assertThat(saved.path("impact").path("inheritingBranches").asInt())
                    .isEqualTo(before.path("impact").path("inheritingBranches").asInt());
            assertThat(saved.path("updatedBy").asText()).isEqualTo("admin");
            assertThat(saved.has("runtimeSync")).isTrue();

            JsonNode seenByEmployee = data(mockMvc.perform(get("/api/v1/bot/system-keywords").cookie(loginAs("zhangsan", "123456"))));
            assertThat(words(seenByEmployee.path("accept"))).containsExactly("是的", "可以啊");

            // Saves are audited under the section, like every other config change; logins write entries too, so look
            JsonNode audits = data(mockMvc.perform(get("/api/v1/admin/audit-logs").cookie(admin)));
            boolean audited = false;
            for (JsonNode entry : audits) {
                audited |= "CONFIG_UPDATE".equals(entry.path("action").asText())
                        && "dialogue".equals(entry.path("targetId").asText());
            }
            assertThat(audited).isTrue();

            mockMvc.perform(get("/internal/v1/bootstrap").header("X-Internal-Token", INTERNAL_TOKEN_VALUE))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.configs.dialogue.accept[1]").value("可以啊"));
        } finally {
            // Other tests read the seeded lists
            putLibrary(admin, DialogueKeywordService.INITIAL_WORDS).andExpect(status().isOk());
        }
    }

    @Test
    void invalidListsAreRejectedWholeAndTheGenericConfigRouteStaysClosed() throws Exception {
        Cookie admin = loginAs("admin", "admin123456");
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < DialogueKeywordService.MAX_WORDS_PER_CATEGORY + 1; i++) {
            tooMany.add("拒绝词" + i);
        }

        // A single character is a whole word: the runtime matches it against a clause on its own ("好。" answers,
        // "你好" does not), so it may be saved
        JsonNode original = getLibrary(admin);
        Map<String, Object> single = new LinkedHashMap<>();
        single.put("enabled", original.path("enabled").asBoolean());
        single.put("accept", List.of("好的", "好", "对"));
        single.put("deny", words(original.path("deny")));
        single.put("refuse", words(original.path("refuse")));
        try {
            JsonNode saved = data(putLibrary(admin, single));
            assertThat(words(saved.path("accept"))).containsExactly("好的", "好", "对");
        } finally {
            assertThat(words(data(putLibrary(admin, original)).path("accept")))
                    .isEqualTo(words(original.path("accept")));
        }

        putLibrary(admin, Map.of("accept", List.of("可".repeat(DialogueKeywordService.MAX_WORD_LENGTH + 1))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("长度")));
        putLibrary(admin, Map.of("refuse", tooMany)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("最多")));
        putLibrary(admin, Map.of("enabled", "yes")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.message").value(containsString("布尔")));
        putLibrary(admin, Map.of("deny", 42)).andExpect(status().isUnprocessableEntity());

        // A rejected save leaves nothing behind, not even the valid words that came with it
        JsonNode untouched = getLibrary(admin);
        assertThat(words(untouched.path("accept"))).isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("accept"));
        assertThat(words(untouched.path("refuse"))).isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("refuse"));

        // The generic config merge has no idea about these rules, so it must not accept the section
        mockMvc.perform(put("/api/v1/admin/configs/dialogue").cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accept\":[\"好\"]}"))
                .andExpect(status().isUnprocessableEntity());
        assertThat(words(getLibrary(admin).path("accept"))).isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("accept"));
    }

    @Test
    void initialListsStayClearOfWordsThatWouldRefuseACustomerWhoAsksUsToStay() {
        // The runtime only skips "挂了" behind "不" or behind a "别" it can tell is addressed to the listener, which
        // leaves "等等别挂了" to the hang-up branch: too narrow to make the word safe for every script
        assertThat(DialogueKeywordService.INITIAL_WORDS.get("refuse"))
                .doesNotContain("挂了")
                .allMatch(w -> w.length() >= DialogueKeywordService.MIN_WORD_LENGTH);
    }

    @Test
    void onlyAdminsEditWhileAnyoneSignedInReads() throws Exception {
        Cookie employee = loginAs("zhangsan", "123456");
        mockMvc.perform(get(LIBRARY_PATH).cookie(employee)).andExpect(status().isForbidden());
        putLibrary(employee, Map.of("accept", List.of("好的"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/v1/bot/system-keywords")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/bot/system-keywords").cookie(employee)).andExpect(status().isOk());
    }

    @Test
    void theListsBelongToThePlatformSoTenantAdminsReadOnlyAndTheirBranchesStillCount() throws Exception {
        Cookie superAdmin = loginAs("admin", "admin123456");
        mockMvc.perform(post("/api/v1/admin/tenants").cookie(superAdmin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "code", "kw_tenant", "name", "关键词租户", "contactName", "王总",
                                "maxUsers", 5, "maxConcurrency", 2,
                                "adminUsername", "kw_admin", "adminDisplayName", "关键词租户管理员",
                                "adminPassword", "password123"))))
                .andExpect(status().isOk());
        Cookie tenantAdmin = loginAs("kw_admin", "password123");

        // A tenant admin neither reads nor edits the lists, and still gets the words to configure branches with
        mockMvc.perform(get(LIBRARY_PATH).cookie(tenantAdmin)).andExpect(status().isForbidden());
        putLibrary(tenantAdmin, Map.of("enabled", false)).andExpect(status().isForbidden());
        JsonNode readOnly = data(mockMvc.perform(get("/api/v1/bot/system-keywords").cookie(tenantAdmin)));
        assertThat(readOnly.path("enabled").asBoolean()).isTrue();
        assertThat(words(readOnly.path("accept"))).isEqualTo(DialogueKeywordService.INITIAL_WORDS.get("accept"));

        // The words reach that tenant's scripts all the same, so its branches belong in the impact
        JsonNode before = getLibrary(superAdmin).path("impact");
        JsonNode created = data(mockMvc.perform(post("/api/v1/bot/scripts").cookie(tenantAdmin)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("name", "其他租户的继承话术")))));
        try {
            JsonNode after = getLibrary(superAdmin).path("impact");
            assertThat(after.path("scriptCount").asInt()).isEqualTo(before.path("scriptCount").asInt() + 1);
            assertThat(after.path("inheritingBranches").asInt())
                    .isEqualTo(before.path("inheritingBranches").asInt() + 3);
        } finally {
            mockMvc.perform(delete("/api/v1/bot/scripts/" + created.path("id").asLong()).cookie(tenantAdmin))
                    .andExpect(status().isOk());
        }
    }

    @Test
    void compilerPassesInheritanceThroughAndANewScriptStartsFromTheSharedWords() throws Exception {
        BotScript script = new BotScript();
        script.setId(998L);
        script.setName("继承透传");
        BotScriptRevision revision = new BotScriptRevision();
        revision.setId(1L);
        revision.setVersionNo(1);
        revision.setSettingsJson("{}");
        revision.setAfterCallJson("[]");
        revision.setFlowsJson(objectMapper.writeValueAsString(Map.of(
                "10", List.of(Map.of("id", 10, "name", "主流程", "nodes", List.of(
                        Map.of("id", 1, "name", "开场", "nodeType", 101, "aiword", "您好", "branches", List.of(
                                Map.of("id", 1, "title", "肯定", "sysName", "SYS_ACCEPT", "checked", true, "keys", "是的", "targetNodeId", 2),
                                Map.of("id", 2, "title", "否定", "sysName", "SYS_DENY", "checked", true, "keys", "", "useSysKeys", false, "targetNodeId", 2),
                                Map.of("id", 3, "title", "拒绝", "sysName", "SYS_REFUSE", "checked", true, "keys", "", "useSysKeys", true, "targetNodeId", 2),
                                Map.of("id", 4, "title", "问价格", "custom", true, "checked", true, "keys", "价格", "useSysKeys", true, "targetNodeId", 2),
                                Map.of("id", 5, "title", "未识别", "sysName", "SYS_UNKNOW", "checked", true, "keys", "", "targetNodeId", 2)
                        )),
                        Map.of("id", 2, "name", "结束", "nodeType", 301, "aiword", "再见", "jumpType", "hangup")
                ))),
                "20", List.of()
        )));

        ScriptGraphCompiler.CompileResult compiled = compiler.compile(script, revision, List.of(), List.of());
        assertThat(compiled.ok()).isTrue();
        JsonNode branches = objectMapper.valueToTree(compiled.graph()).path("nodes").path("1").path("branches");
        // Absent means inherit: graphs saved before the field existed keep working
        assertThat(branches.get(0).path("useSysKeys").asBoolean()).isTrue();
        assertThat(branches.get(1).path("useSysKeys").asBoolean()).isFalse();
        assertThat(branches.get(2).path("useSysKeys").asBoolean()).isTrue();
        // Only the three intent branches can inherit, whatever a custom branch claims
        assertThat(branches.get(3).path("useSysKeys").asBoolean()).isFalse();
        assertThat(branches.get(4).path("useSysKeys").asBoolean()).isFalse();
        // The shared words are merged at call time and never baked into the patterns
        assertThat(branches.get(0).path("patterns").toString()).isEqualTo("[\"是的\"]");

        Cookie admin = loginAs("admin", "admin123456");
        JsonNode impactBefore = getLibrary(admin).path("impact");
        JsonNode created = data(mockMvc.perform(post("/api/v1/bot/scripts").cookie(admin)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("name", "系统词继承默认话术")))));
        long scriptId = created.path("id").asLong();
        try {
            JsonNode workspace = data(mockMvc.perform(get("/api/v1/bot/scripts/" + scriptId).cookie(admin)));
            JsonNode defaults = workspace.path("flows").path("10").get(0).path("nodes").get(0).path("branches");
            assertThat(titles(defaults)).containsExactly("拒绝", "否定", "肯定", "未识别");
            for (JsonNode branch : defaults) {
                assertThat(branch.path("keys").asText()).isEmpty();
            }
            assertThat(flags(defaults)).containsExactly(true, true, true, false);

            JsonNode impactAfter = getLibrary(admin).path("impact");
            assertThat(impactAfter.path("scriptCount").asInt()).isEqualTo(impactBefore.path("scriptCount").asInt() + 1);
            assertThat(impactAfter.path("inheritingBranches").asInt())
                    .isEqualTo(impactBefore.path("inheritingBranches").asInt() + 3);
        } finally {
            mockMvc.perform(delete("/api/v1/bot/scripts/" + scriptId).cookie(admin)).andExpect(status().isOk());
        }
    }

    private static List<String> words(JsonNode array) {
        List<String> out = new ArrayList<>();
        array.forEach(node -> out.add(node.asText()));
        return out;
    }

    private static List<String> titles(JsonNode branches) {
        List<String> out = new ArrayList<>();
        branches.forEach(node -> out.add(node.path("title").asText()));
        return out;
    }

    private static List<Boolean> flags(JsonNode branches) {
        List<Boolean> out = new ArrayList<>();
        branches.forEach(node -> out.add(node.path("useSysKeys").asBoolean()));
        return out;
    }
}
