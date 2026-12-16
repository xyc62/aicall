package com.aicall;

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
        "spring.datasource.url=jdbc:h2:mem:aicall_bot_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999"
})
class BotCompilerAndApiTests {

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

    @Test
    void botWorkspaceCrudCompileAndSemanticLabelsPersist() throws Exception {
        Cookie cookie = loginAs("admin", "admin123456");

        // 1. Seeded groups, scripts, and semantic labels exist
        mockMvc.perform(get("/api/v1/bot/groups").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2));

        MvcResult listRes = mockMvc.perform(get("/api/v1/bot/scripts").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("XYT86100-本科招生-成熟"))
                .andReturn();
        long seededId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").get(0).path("id").asLong();

        // 2. Get full 9-tab workspace for seeded script
        mockMvc.perform(get("/api/v1/bot/scripts/" + seededId).cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.flows['10'].length()").value(2))
                .andExpect(jsonPath("$.data.flows['20'].length()").value(1))
                .andExpect(jsonPath("$.data.kbItems.length()").value(4));

        // 3. Create new script, save workspace, compile & reload, then delete
        MvcResult createRes = mockMvc.perform(post("/api/v1/bot/scripts")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "S2回归测试话术", "category", "pro"))))
                .andExpect(status().isOk())
                .andReturn();
        long newId = objectMapper.readTree(createRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(post("/api/v1/bot/scripts/" + newId + "/reload").cookie(cookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.compiledHash").isNotEmpty())
                .andExpect(jsonPath("$.data.nodeCount").value(2));

        // Cannot delete enabled seeded script
        mockMvc.perform(delete("/api/v1/bot/scripts/" + seededId).cookie(cookie))
                .andExpect(status().isUnprocessableEntity());

        // Can delete non-enabled new script
        mockMvc.perform(delete("/api/v1/bot/scripts/" + newId).cookie(cookie))
                .andExpect(status().isOk());

        // 4. RBAC: Employee cannot delete/overwrite admin's script or manage global groups/labels
        Cookie empCookie = loginAs("zhangsan", "123456");
        mockMvc.perform(post("/api/v1/bot/groups")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "越权分组"))))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete("/api/v1/bot/scripts/" + seededId).cookie(empCookie))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/v1/bot/scripts/" + seededId + "/publish").cookie(empCookie))
                .andExpect(status().isForbidden());

        // 5. Semantic labels create & delete (admin only)
        MvcResult lblRes = mockMvc.perform(post("/api/v1/bot/semantic-labels")
                        .cookie(cookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("name", "测试预约意向", "keys", "明天来,发定位"))))
                .andExpect(status().isOk())
                .andReturn();
        long lblId = objectMapper.readTree(lblRes.getResponse().getContentAsString())
                .path("data").path("id").asLong();

        mockMvc.perform(delete("/api/v1/bot/semantic-labels/" + lblId).cookie(cookie))
                .andExpect(status().isOk());
    }

    @Test
    void compilerDetectsJumpCyclesAndDanglingEdgesAndUnsafeRegex() throws Exception {
        BotScript s = new BotScript();
        s.setId(999L);
        s.setName("异常图检测");

        // Pure 301 cycle between flow 10 -> flow 20 -> flow 10
        String cycleFlows = objectMapper.writeValueAsString(Map.of(
                "10", List.of(
                        Map.of("id", 10, "name", "F1", "nodes", List.of(
                                Map.of("id", 1, "name", "J1", "nodeType", 301, "jumpType", "specified", "jumpTargetFlowId", 20)
                        )),
                        Map.of("id", 20, "name", "F2", "nodes", List.of(
                                Map.of("id", 2, "name", "J2", "nodeType", 301, "jumpType", "specified", "jumpTargetFlowId", 10)
                        ))
                ),
                "20", List.of()
        ));
        BotScriptRevision revCycle = new BotScriptRevision();
        revCycle.setId(1L);
        revCycle.setVersionNo(1);
        revCycle.setFlowsJson(cycleFlows);
        revCycle.setSettingsJson("{}");
        revCycle.setAfterCallJson("[]");

        ScriptGraphCompiler.CompileResult cycleResult = compiler.compile(s, revCycle, List.of(), List.of());
        assertThat(cycleResult.ok()).isFalse();
        assertThat(cycleResult.errors()).anyMatch(e -> e.contains("死循环"));

        // Dangling branch target + unsafe ReDoS regex produces warnings and downgrades pattern safely
        String warnFlows = objectMapper.writeValueAsString(Map.of(
                "10", List.of(Map.of("id", 10, "name", "主流程", "nodes", List.of(
                        Map.of("id", 1, "name", "开场", "nodeType", 101, "aiword", "您好", "branches", List.of(
                                Map.of("id", 1, "title", "危险正则", "checked", true, "keys", "(a+)+$,正常词", "targetNodeId", 99999)
                        ))
                ))),
                "20", List.of()
        ));
        BotScriptRevision revWarn = new BotScriptRevision();
        revWarn.setId(2L);
        revWarn.setVersionNo(1);
        revWarn.setFlowsJson(warnFlows);
        revWarn.setSettingsJson("{}");
        revWarn.setAfterCallJson("[]");

        ScriptGraphCompiler.CompileResult warnResult = compiler.compile(s, revWarn, List.of(), List.of());
        assertThat(warnResult.ok()).isTrue();
        assertThat(warnResult.warnings()).anyMatch(w -> w.contains("已删除节点"));
        assertThat(warnResult.warnings()).anyMatch(w -> w.contains("不安全正则"));
        // Verify Python-compatible escaping (no Java \Q...\E)
        String graphJson = objectMapper.writeValueAsString(warnResult.graph());
        assertThat(graphJson).doesNotContain("\\Q").doesNotContain("\\E");
    }

    @Test
    void botVoicesListAndScriptAudioKeyValidation() throws Exception {
        Cookie admin = loginAs("admin", "admin123456");

        // Approved clone voices endpoint accessible for script audio clone synthesis
        mockMvc.perform(get("/api/v1/bot/voices").cookie(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // Script audio list gracefully handles offline voice-runtime
        mockMvc.perform(get("/api/v1/bot/scripts/1/audio").cookie(admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isMap());

        // Reject unsafe itemKey (path traversal / invalid chars) & empty text
        mockMvc.perform(post("/api/v1/bot/scripts/1/audio/bad.key!/synthesize")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"测试\"}"))
                .andExpect(status().isUnprocessableEntity());

        mockMvc.perform(post("/api/v1/bot/scripts/1/audio/flow_101/synthesize")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"   \"}"))
                .andExpect(status().isUnprocessableEntity());

        mockMvc.perform(post("/api/v1/bot/scripts/1/audio/flow_101/upload")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"audioBase64\":\"\"}"))
                .andExpect(status().isUnprocessableEntity());

        // Reject unauthorized / non-existent cloned voice in clone mode (P0-1 / P1-4)
        mockMvc.perform(post("/api/v1/bot/scripts/1/audio/flow_101/synthesize")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"测试\",\"mode\":\"clone\",\"voiceCode\":\"clone:other_tenant_voice\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void saveWorkspacePreservesKnowledgeItemIdsForAudioStability() throws Exception {
        Cookie admin = loginAs("admin", "admin123456");

        String wsBeforeJson = mockMvc.perform(get("/api/v1/bot/scripts/1").cookie(admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode beforeKbs = objectMapper.readTree(wsBeforeJson).path("data").path("kbItems");
        assertThat(beforeKbs.size()).isGreaterThan(0);
        List<Long> beforeIds = new java.util.ArrayList<>();
        beforeKbs.forEach(k -> beforeIds.add(k.path("id").asLong()));

        // Re-save the exact same kbItems -> every existing knowledge ID MUST remain identical!
        Map<String, Object> saveBody = Map.of(
                "kbItems", objectMapper.convertValue(beforeKbs, List.class),
                "kbGroups", objectMapper.convertValue(objectMapper.readTree(wsBeforeJson).path("data").path("kbGroups"), List.class)
        );
        String wsAfterJson = mockMvc.perform(put("/api/v1/bot/scripts/1/workspace")
                        .cookie(admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(saveBody)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode afterKbs = objectMapper.readTree(wsAfterJson).path("data").path("kbItems");
        List<Long> afterIds = new java.util.ArrayList<>();
        afterKbs.forEach(k -> afterIds.add(k.path("id").asLong()));

        assertThat(afterIds).containsExactlyElementsOf(beforeIds);
    }
}
