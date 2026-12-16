package com.aicall.module.crm.controller;

import com.aicall.common.R;
import com.aicall.module.crm.service.CrmService;
import com.aicall.security.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/crm")
public class CrmController {
    private final CrmService crmService;

    public CrmController(CrmService crmService) {
        this.crmService = crmService;
    }

    // ==================== My Customers ====================

    @GetMapping("/customers")
    public R<List<Map<String, Object>>> listMyCustomers(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String grade,
            @RequestParam(defaultValue = "all") String status,
            HttpServletRequest req
    ) {
        return R.ok(crmService.listMyCustomers(AuthContext.get(req), q, grade, status));
    }

    @PostMapping("/customers")
    public R<Map<String, Object>> createCustomer(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(crmService.createCustomer(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @PutMapping("/customers/{id}")
    public R<Map<String, Object>> updateCustomer(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(crmService.updateCustomer(AuthContext.get(req), id, body == null ? Map.of() : body));
    }

    @PostMapping("/customers/{id}/release")
    public R<Map<String, Object>> releaseToSea(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        String reason = body != null && body.get("reason") != null ? String.valueOf(body.get("reason")) : "";
        return R.ok(crmService.releaseToSea(AuthContext.get(req), id, reason));
    }

    @DeleteMapping("/customers/{id}")
    public R<Map<String, Object>> deleteCustomer(@PathVariable Long id, HttpServletRequest req) {
        crmService.deleteCustomer(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    // ==================== Customer Sea ====================

    @GetMapping("/sea")
    public R<List<Map<String, Object>>> listSea(
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "") String grade,
            HttpServletRequest req
    ) {
        return R.ok(crmService.listSeaCustomers(AuthContext.get(req), q, grade));
    }

    @PostMapping("/sea/{id}/claim")
    public R<Map<String, Object>> claimFromSea(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(crmService.claimFromSea(AuthContext.get(req), id));
    }

    // ==================== Work Reminders ====================

    @GetMapping("/reminders")
    public R<List<Map<String, Object>>> listReminders(
            @RequestParam(defaultValue = "all") String status,
            HttpServletRequest req
    ) {
        return R.ok(crmService.listReminders(AuthContext.get(req), status));
    }

    @PostMapping("/reminders")
    public R<Map<String, Object>> createReminder(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(crmService.createReminder(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @PostMapping("/reminders/{id}/status")
    public R<Map<String, Object>> setReminderStatus(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        String status = body != null && body.get("status") != null ? String.valueOf(body.get("status")) : "done";
        return R.ok(crmService.setReminderStatus(AuthContext.get(req), id, status));
    }

    @DeleteMapping("/reminders/{id}")
    public R<Map<String, Object>> deleteReminder(@PathVariable Long id, HttpServletRequest req) {
        crmService.deleteReminder(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }
}
