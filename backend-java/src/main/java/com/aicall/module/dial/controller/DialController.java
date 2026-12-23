package com.aicall.module.dial.controller;

import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.module.dial.service.DialService;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.security.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1")
public class DialController {
    private final DialService dialService;
    private final LiveCallService liveCallService;

    public DialController(DialService dialService, LiveCallService liveCallService) {
        this.dialService = dialService;
        this.liveCallService = liveCallService;
    }

    // ==================== Leads (名单数据) ====================

    @GetMapping("/dial/leads")
    public R<Map<String, Object>> listLeads(
            @RequestParam(required = false) Long taskId,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "") String q,
            HttpServletRequest req
    ) {
        return R.ok(dialService.listLeads(AuthContext.get(req), taskId, status, q));
    }

    @PostMapping("/dial/leads/import")
    public R<Map<String, Object>> importLeads(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        Long taskId = parseOptionalLong(body != null ? body.get("taskId") : null);
        String batchNo = body != null && body.get("batchNo") != null ? String.valueOf(body.get("batchNo")) : "";
        String rawText = body != null && body.get("rawText") != null ? String.valueOf(body.get("rawText")) : "";
        return R.ok(dialService.importLeads(AuthContext.get(req), taskId, batchNo, rawText));
    }

    @DeleteMapping("/dial/leads/{id}")
    public R<Map<String, Object>> deleteLead(@PathVariable Long id, HttpServletRequest req) {
        dialService.deleteLead(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    @PostMapping("/dial/leads/bind-task")
    public R<Map<String, Object>> bindBatchToTask(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String batchNo = body != null && body.get("batchNo") != null ? String.valueOf(body.get("batchNo")) : "";
        Long taskId = parseOptionalLong(body != null ? body.get("taskId") : null);
        return R.ok(dialService.bindBatchToTask(AuthContext.get(req), batchNo, taskId));
    }

    // ==================== Tasks (多任务呼叫) ====================

    @GetMapping("/dial/tasks")
    public R<Map<String, Object>> listTasks(HttpServletRequest req) {
        return R.ok(dialService.listTasksWithOptions(AuthContext.get(req)));
    }

    @PostMapping("/dial/tasks")
    public R<Map<String, Object>> createTask(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(dialService.createTask(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @PostMapping("/dial/tasks/{id}/start")
    public R<Map<String, Object>> startTask(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(dialService.setTaskStatus(AuthContext.get(req), id, "running"));
    }

    @PostMapping("/dial/tasks/{id}/pause")
    public R<Map<String, Object>> pauseTask(@PathVariable Long id, HttpServletRequest req) {
        return R.ok(dialService.setTaskStatus(AuthContext.get(req), id, "paused"));
    }

    @DeleteMapping("/dial/tasks/{id}")
    public R<Map<String, Object>> deleteTask(@PathVariable Long id, HttpServletRequest req) {
        dialService.deleteTask(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    // ==================== Live Calls (正在呼叫实时监看与干预) ====================

    @GetMapping("/calls/live")
    public R<Map<String, Object>> getLiveCalls(HttpServletRequest req) {
        return R.ok(liveCallService.getLiveSnapshot(AuthContext.get(req)));
    }

    @PostMapping("/calls/live/quick-dial")
    public R<Map<String, Object>> quickDial(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        return R.ok(dialService.startQuickCall(AuthContext.get(req), body == null ? Map.of() : body));
    }

    @PostMapping("/calls/live/{callUuid}/monitor")
    public R<Map<String, Object>> monitor(@PathVariable String callUuid, @RequestBody Map<String, Object> body, HttpServletRequest req) {
        boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
        return R.ok(liveCallService.setMonitor(AuthContext.get(req), callUuid, enabled));
    }

    @PostMapping("/calls/live/{callUuid}/handover")
    public R<Map<String, Object>> handover(@PathVariable String callUuid, @RequestBody Map<String, Object> body, HttpServletRequest req) {
        boolean enabled = body != null && Boolean.TRUE.equals(body.get("enabled"));
        return R.ok(liveCallService.setHandover(AuthContext.get(req), callUuid, enabled));
    }

    @PostMapping("/calls/live/{callUuid}/agent-say")
    public R<Map<String, Object>> agentSay(@PathVariable String callUuid, @RequestBody Map<String, Object> body, HttpServletRequest req) {
        String text = body != null && body.get("text") != null ? String.valueOf(body.get("text")) : "";
        return R.ok(liveCallService.agentSay(AuthContext.get(req), callUuid, text));
    }

    @PostMapping("/calls/live/{callUuid}/customer-say")
    public R<Map<String, Object>> customerSay(@PathVariable String callUuid, @RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        String text = body != null && body.get("text") != null ? String.valueOf(body.get("text")) : "";
        return R.ok(liveCallService.customerSay(AuthContext.get(req), callUuid, text));
    }

    @PostMapping("/calls/live/{callUuid}/mark-valid")
    public R<Map<String, Object>> markValid(@PathVariable String callUuid, @RequestBody Map<String, Object> body, HttpServletRequest req) {
        boolean valid = body == null || !Boolean.FALSE.equals(body.get("valid"));
        return R.ok(liveCallService.markValid(AuthContext.get(req), callUuid, valid));
    }

    @PostMapping("/calls/live/{callUuid}/remark")
    public R<Map<String, Object>> saveRemark(@PathVariable String callUuid, @RequestBody Map<String, Object> body, HttpServletRequest req) {
        String remark = body != null && body.get("remark") != null ? String.valueOf(body.get("remark")) : "";
        return R.ok(liveCallService.saveRemark(AuthContext.get(req), callUuid, remark));
    }

    @PostMapping("/calls/live/{callUuid}/hangup")
    public R<Map<String, Object>> hangup(@PathVariable String callUuid, HttpServletRequest req) {
        return R.ok(liveCallService.hangup(AuthContext.get(req), callUuid));
    }

    private Long parseOptionalLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BizException(422, "taskId 参数格式非法");
        }
    }
}
