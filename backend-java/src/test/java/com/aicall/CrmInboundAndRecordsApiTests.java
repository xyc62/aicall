package com.aicall;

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

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("dev")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:aicall_s4_test;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "aicall.voice-runtime.base-url=http://127.0.0.1:19999"
})
class CrmInboundAndRecordsApiTests {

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
    void crmSeaAtomicClaimReleaseRemindersAndRbacWork() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");
        Cookie empCookie = loginAs("zhangsan", "123456");

        // 1. Seeded sea customers exist and employee can claim one atomically
        MvcResult seaRes = mockMvc.perform(get("/api/v1/crm/sea").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andReturn();
        long seaId = objectMapper.readTree(seaRes.getResponse().getContentAsString())
                .path("data").get(0).path("id").asLong();

        // First claim succeeds
        mockMvc.perform(post("/api/v1/crm/sea/" + seaId + "/claim").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("following"));

        // Second claim on same sea customer returns 409 Conflict (atomic guard)
        mockMvc.perform(post("/api/v1/crm/sea/" + seaId + "/claim").cookie(adminCookie))
                .andExpect(status().isConflict());

        // Employee sees claimed customer in my customers + auto-created reminder
        mockMvc.perform(get("/api/v1/crm/customers").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));
        MvcResult remRes = mockMvc.perform(get("/api/v1/crm/reminders?status=pending").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andReturn();
        long remId = objectMapper.readTree(remRes.getResponse().getContentAsString())
                .path("data").get(0).path("id").asLong();

        // Employee completes reminder
        mockMvc.perform(post("/api/v1/crm/reminders/" + remId + "/status")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "done"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("done"));

        // Employee cannot edit admin's seeded customer
        MvcResult adminCustRes = mockMvc.perform(get("/api/v1/crm/customers").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode adminCusts = objectMapper.readTree(adminCustRes.getResponse().getContentAsString()).path("data");
        long adminOnlyId = -1;
        for (JsonNode n : adminCusts) {
            if (n.path("ownerUserId").asLong() == 1L) {
                adminOnlyId = n.path("id").asLong();
                break;
            }
        }
        assertThat(adminOnlyId).isPositive();
        mockMvc.perform(delete("/api/v1/crm/customers/" + adminOnlyId).cookie(empCookie))
                .andExpect(status().isForbidden());

        // Admin cannot directly edit a sea customer (must claim first, prevents orphan records)
        long anotherSeaId = objectMapper.readTree(seaRes.getResponse().getContentAsString())
                .path("data").get(1).path("id").asLong();
        mockMvc.perform(put("/api/v1/crm/customers/" + anotherSeaId)
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("grade", "A类(较强)"))))
                .andExpect(status().isUnprocessableEntity());

        // Invalid datetime format returns 422 instead of silently falling back
        mockMvc.perform(post("/api/v1/crm/reminders")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("title", "测试格式", "remindAt", "not-a-date"))))
                .andExpect(status().isUnprocessableEntity());

        // Employee releases claimed customer back to sea
        mockMvc.perform(post("/api/v1/crm/customers/" + seaId + "/release")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("reason", "回归测试退回"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.released").value(true));
    }

    @Test
    void inboundRoutesRbacAndRecordsDashboardEndpointsWork() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");
        Cookie empCookie = loginAs("zhangsan", "123456");

        // 1. Seeded inbound routes load; employee can read but cannot write
        MvcResult listRes = mockMvc.perform(get("/api/v1/inbound/routes").cookie(empCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.routes.length()").value(2))
                .andExpect(jsonPath("$.data.canManage").value(false))
                .andReturn();
        long scriptId = objectMapper.readTree(listRes.getResponse().getContentAsString())
                .path("data").path("scripts").get(0).path("id").asLong();

        mockMvc.perform(post("/api/v1/inbound/routes")
                        .cookie(empCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "calleePattern", "400-999-0000",
                                "scriptId", scriptId,
                                "transferTarget", "测试组",
                                "enabled", true
                        ))))
                .andExpect(status().isForbidden());

        // Admin creates & deletes an inbound route cleanly
        MvcResult created = mockMvc.perform(post("/api/v1/inbound/routes")
                        .cookie(adminCookie)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "calleePattern", "400-999-0000",
                                "scriptId", scriptId,
                                "transferTarget", "测试组",
                                "enabled", true
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.calleePattern").value("400-999-0000"))
                .andReturn();
        long routeId = objectMapper.readTree(created.getResponse().getContentAsString()).path("data").path("id").asLong();
        mockMvc.perform(delete("/api/v1/inbound/routes/" + routeId).cookie(adminCookie))
                .andExpect(status().isOk());

        // 2. Records list, CSV export, and dashboard stats endpoints work cleanly
        mockMvc.perform(get("/api/v1/calls/records").cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.summary.total").isNumber());

        MvcResult csvRes = mockMvc.perform(get("/api/v1/calls/records/export").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(csvRes.getResponse().getContentAsString()).contains("通话UUID");

        mockMvc.perform(get("/api/v1/stats/dashboard").cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trend.length()").value(7))
                .andExpect(jsonPath("$.data.intentStats.length()").value(5));
    }
}
