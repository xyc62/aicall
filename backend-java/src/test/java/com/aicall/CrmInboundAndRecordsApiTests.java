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

    @Test
    void callRecordsTimeRangeFiltersListSummaryAndExport() throws Exception {
        Cookie adminCookie = loginAs("admin", "admin123456");
        JsonNode all = objectMapper.readTree(mockMvc.perform(get("/api/v1/calls/records").cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("data");
        long allTotal = all.path("total").asLong();

        // Wide range covering everything matches the unfiltered list and KPI
        JsonNode wide = objectMapper.readTree(mockMvc.perform(get("/api/v1/calls/records")
                        .param("startTime", "2000-01-01 00:00:00")
                        .param("endTime", "2099-12-31 23:59:59")
                        .cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value((int) allTotal))
                .andExpect(jsonPath("$.data.summary.total").value((int) allTotal))
                .andReturn().getResponse().getContentAsString()).path("data");
        assertThat(wide.path("summary").path("total").asLong()).isEqualTo(wide.path("total").asLong());

        if (allTotal > 0) {
            // Pin a 1-second window around one real record: list and summary KPI must agree, rows must fall inside
            String createdAt = all.path("records").get(0).path("createdAt").asText();
            assertThat(createdAt).isNotEmpty();
            java.time.LocalDateTime t = java.time.LocalDateTime.parse(createdAt.replace(' ', 'T'));
            String start = t.minusSeconds(1).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String end = t.plusSeconds(1).format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            int inWindow = 0;
            for (JsonNode r : all.path("records")) {
                String c = r.path("createdAt").asText();
                if (!c.isEmpty() && c.compareTo(start) >= 0 && c.compareTo(end) <= 0) inWindow++;
            }

            JsonNode win = objectMapper.readTree(mockMvc.perform(get("/api/v1/calls/records")
                            .param("startTime", start)
                            .param("endTime", end)
                            .cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).path("data");
            assertThat(win.path("total").asLong()).isGreaterThanOrEqualTo(inWindow).isLessThanOrEqualTo(allTotal);
            for (JsonNode r : win.path("records")) {
                String c = r.path("createdAt").asText();
                assertThat(c).isGreaterThanOrEqualTo(start).isLessThanOrEqualTo(end);
            }
            assertThat(win.path("summary").path("total").asLong()).isEqualTo(win.path("total").asLong());

            // A closed window past the latest record returns zero rows and zeroed KPIs
            java.time.LocalDateTime dayAfter = t.toLocalDate().plusDays(1).atStartOfDay();
            String dayStart = dayAfter.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            mockMvc.perform(get("/api/v1/calls/records")
                            .param("startTime", dayStart)
                            .param("endTime", dayStart.substring(0, 10) + " 23:59:59")
                            .cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0))
                    .andExpect(jsonPath("$.data.records").isEmpty())
                    .andExpect(jsonPath("$.data.summary.total").value(0))
                    .andExpect(jsonPath("$.data.summary.connected").value(0))
                    .andExpect(jsonPath("$.data.summary.intentAB").value(0))
                    .andExpect(jsonPath("$.data.summary.validCount").value(0));

            // Date-only range: every exported row is on that day, and the T separator is accepted on the list
            String day = createdAt.substring(0, 10);
            JsonNode byDay = objectMapper.readTree(mockMvc.perform(get("/api/v1/calls/records")
                            .param("startTime", day)
                            .param("endTime", day)
                            .cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString()).path("data");
            for (JsonNode r : byDay.path("records")) {
                assertThat(r.path("createdAt").asText()).startsWith(day);
            }
            assertThat(byDay.path("summary").path("total").asLong()).isEqualTo(byDay.path("total").asLong());
            assertThat(byDay.path("total").asLong()).isPositive();
            mockMvc.perform(get("/api/v1/calls/records")
                            .param("startTime", day + "T00:00:00")
                            .param("endTime", day + "T23:59:59")
                            .cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value((int) byDay.path("total").asLong()));

            // CSV export honours the same range
            String csv = mockMvc.perform(get("/api/v1/calls/records/export")
                            .param("startTime", day)
                            .param("endTime", day)
                            .cookie(adminCookie))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            assertThat(csv).contains("通话UUID");
            assertThat(csv.split("\n", -1).length - 2).isLessThanOrEqualTo((int) byDay.path("total").asLong());
            assertThat(csv).doesNotContain("2099-");
        }

        // Future range: nothing on the list nor in the export
        mockMvc.perform(get("/api/v1/calls/records")
                        .param("startTime", "2098-01-01 00:00:00")
                        .param("endTime", "2099-12-31 23:59:59")
                        .cookie(adminCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0))
                .andExpect(jsonPath("$.data.summary.total").value(0));
        String emptyCsv = mockMvc.perform(get("/api/v1/calls/records/export")
                        .param("startTime", "2098-01-01")
                        .param("endTime", "2099-12-31")
                        .cookie(adminCookie))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(emptyCsv).doesNotContain("2098-").doesNotContain("2099-");

        // start > end, and malformed values, are rejected with 422
        mockMvc.perform(get("/api/v1/calls/records")
                        .param("startTime", "2099-12-31 23:59:59")
                        .param("endTime", "2098-01-01 00:00:00")
                        .cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/calls/records")
                        .param("startTime", "2099-12-31")
                        .param("endTime", "2098-01-01")
                        .cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/calls/records/export")
                        .param("startTime", "2099-12-31 00:00:00")
                        .param("endTime", "2098-01-01 00:00:00")
                        .cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/calls/records").param("startTime", "2026-13-45").cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/calls/records").param("endTime", "not-a-date").cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
        mockMvc.perform(get("/api/v1/calls/records/export").param("startTime", "abc").cookie(adminCookie))
                .andExpect(status().isUnprocessableEntity());
    }
}
