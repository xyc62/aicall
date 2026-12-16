package com.aicall.module.inbound.controller;

import com.aicall.common.R;
import com.aicall.module.inbound.service.InboundService;
import com.aicall.security.AuthContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/inbound/routes")
public class InboundController {
    private final InboundService inboundService;

    public InboundController(InboundService inboundService) {
        this.inboundService = inboundService;
    }

    @GetMapping
    public R<Map<String, Object>> listRoutes(HttpServletRequest req) {
        return R.ok(inboundService.listRoutesWithOptions(AuthContext.get(req)));
    }

    @PostMapping
    public R<Map<String, Object>> createRoute(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        return R.ok(inboundService.saveRoute(AuthContext.get(req), null, body == null ? Map.of() : body));
    }

    @PutMapping("/{id}")
    public R<Map<String, Object>> updateRoute(
            @PathVariable Long id,
            @RequestBody Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(inboundService.saveRoute(AuthContext.get(req), id, body == null ? Map.of() : body));
    }

    @DeleteMapping("/{id}")
    public R<Map<String, Object>> deleteRoute(@PathVariable Long id, HttpServletRequest req) {
        inboundService.deleteRoute(AuthContext.get(req), id);
        return R.ok(Map.of("deleted", true));
    }

    @PostMapping("/{id}/simulate")
    public R<Map<String, Object>> simulateInbound(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body,
            HttpServletRequest req
    ) {
        return R.ok(inboundService.simulateInboundCall(AuthContext.get(req), id, body == null ? Map.of() : body));
    }
}
