package com.aicall.module.inbound.service;

import com.aicall.bridge.VoiceRuntimeClient;
import com.aicall.common.BizException;
import com.aicall.module.admin.entity.CallBlacklist;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.mapper.CallBlacklistMapper;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.bot.entity.BotScript;
import com.aicall.module.bot.mapper.BotScriptMapper;
import com.aicall.module.bot.service.BotScriptService;
import com.aicall.module.dial.entity.CallRecord;
import com.aicall.module.dial.entity.DialLead;
import com.aicall.module.dial.entity.DialTask;
import com.aicall.module.dial.mapper.CallRecordMapper;
import com.aicall.module.dial.service.LiveCallService;
import com.aicall.module.inbound.entity.InboundRoute;
import com.aicall.module.inbound.mapper.InboundRouteMapper;
import com.aicall.security.AuthUser;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class InboundService {
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern PHONE_CLEAN = Pattern.compile("[^0-9+]");

    private final InboundRouteMapper routeMapper;
    private final SipLineMapper lineMapper;
    private final BotScriptMapper scriptMapper;
    private final CallRecordMapper callRecordMapper;
    private final CallBlacklistMapper blacklistMapper;
    private final BotScriptService botScriptService;
    private final LiveCallService liveCallService;
    private final VoiceRuntimeClient runtimeClient;
    private final AuditLogService auditLogService;
    private final TenantService tenantService;
    private final ObjectMapper objectMapper;

    public InboundService(
            InboundRouteMapper routeMapper,
            SipLineMapper lineMapper,
            BotScriptMapper scriptMapper,
            CallRecordMapper callRecordMapper,
            CallBlacklistMapper blacklistMapper,
            BotScriptService botScriptService,
            LiveCallService liveCallService,
            VoiceRuntimeClient runtimeClient,
            AuditLogService auditLogService,
            TenantService tenantService,
            ObjectMapper objectMapper
    ) {
        this.routeMapper = routeMapper;
        this.lineMapper = lineMapper;
        this.scriptMapper = scriptMapper;
        this.callRecordMapper = callRecordMapper;
        this.blacklistMapper = blacklistMapper;
        this.botScriptService = botScriptService;
        this.liveCallService = liveCallService;
        this.runtimeClient = runtimeClient;
        this.auditLogService = auditLogService;
        this.tenantService = tenantService;
        this.objectMapper = objectMapper;
    }

    public Map<String, Object> listRoutesWithOptions(AuthUser user) {
        List<InboundRoute> routes = routeMapper.selectList(new LambdaQueryWrapper<InboundRoute>()
                .eq(InboundRoute::getTenantId, user.tenantId())
                .orderByDesc(InboundRoute::getEnabled)
                .orderByAsc(InboundRoute::getId));

        Map<Long, String> lineNames = new HashMap<>();
        List<Map<String, Object>> lineOptions = new ArrayList<>();
        for (SipLine l : lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                .eq(SipLine::getTenantId, user.tenantId()).orderByAsc(SipLine::getId))) {
            lineNames.put(l.getId(), l.getName());
            lineOptions.add(Map.of("id", l.getId(), "name", l.getName(), "enabled", l.getEnabled() != null && l.getEnabled() == 1));
        }

        Map<Long, String> scriptNames = new HashMap<>();
        List<Map<String, Object>> scriptOptions = new ArrayList<>();
        for (BotScript s : scriptMapper.selectList(new LambdaQueryWrapper<BotScript>()
                .eq(BotScript::getTenantId, user.tenantId()).orderByAsc(BotScript::getId))) {
            scriptNames.put(s.getId(), s.getName());
            scriptOptions.add(Map.of("id", s.getId(), "name", s.getName(), "enabled", s.getEnabled() != null && s.getEnabled() == 1));
        }

        LocalDateTime todayStart = LocalDate.now().atStartOfDay();
        LambdaQueryWrapper<CallRecord> inbQw = new LambdaQueryWrapper<CallRecord>()
                .eq(CallRecord::getTenantId, user.tenantId())
                .eq(CallRecord::getDirection, "inbound")
                .ge(CallRecord::getCreatedAt, todayStart);
        if (!user.isAdmin()) {
            inbQw.eq(CallRecord::getOwnerUserId, user.id());
        }
        long todayInboundTotal = callRecordMapper.selectCount(inbQw);

        List<Map<String, Object>> views = routes.stream().map(r -> toRouteView(r, lineNames, scriptNames)).toList();
        return Map.of(
                "routes", views,
                "lines", lineOptions,
                "scripts", scriptOptions,
                "todayInboundTotal", todayInboundTotal,
                "canManage", user.isAdmin()
        );
    }

    public Map<String, Object> saveRoute(AuthUser user, Long id, Map<String, Object> body) {
        if (!user.isAdmin()) {
            throw new BizException(403, "仅系统管理员可新增或修改呼入接待路由");
        }
        String callee = str(body.get("calleePattern"), "");
        if (callee.isEmpty() || callee.length() > 64) {
            throw new BizException(422, "接入号码规则不能为空且不超过 64 字符");
        }
        Long lineId = toLong(body.get("lineId"));
        if (lineId != null) {
            SipLine l = lineMapper.selectById(lineId);
            if (l == null || !Objects.equals(l.getTenantId(), user.tenantId())) {
                throw new BizException(422, "所选接入线路不存在");
            }
        }
        Long scriptId = toLong(body.get("scriptId"));
        if (scriptId == null) {
            throw new BizException(422, "请选择呼入首接话术");
        }
        BotScript s = scriptMapper.selectById(scriptId);
        if (s == null || !Objects.equals(s.getTenantId(), user.tenantId())) {
            throw new BizException(422, "所选接待话术不存在");
        }
        String transfer = truncate(str(body.get("transferTarget"), "人工顾问坐席组"), 64);
        int enabled = toBool(body.get("enabled"), true) ? 1 : 0;

        InboundRoute route;
        if (id != null && id > 0) {
            route = routeMapper.selectById(id);
            if (route == null || !Objects.equals(route.getTenantId(), user.tenantId())) {
                throw new BizException(404, "呼入路由不存在");
            }
            route.setLineId(lineId);
            route.setCalleePattern(callee);
            route.setScriptId(scriptId);
            route.setTransferTarget(transfer);
            route.setEnabled(enabled);
            routeMapper.updateById(route);
            auditLogService.record(user.tenantId(), user.username(), "INBOUND_ROUTE_UPDATE", "inbound_route", String.valueOf(id),
                    "更新呼入路由 " + callee);
        } else {
            route = new InboundRoute();
            route.setTenantId(user.tenantId());
            route.setLineId(lineId);
            route.setCalleePattern(callee);
            route.setScriptId(scriptId);
            route.setTransferTarget(transfer);
            route.setEnabled(enabled);
            route.setCreatedAt(LocalDateTime.now());
            routeMapper.insert(route);
            auditLogService.record(user.tenantId(), user.username(), "INBOUND_ROUTE_CREATE", "inbound_route", String.valueOf(route.getId()),
                    "新增呼入路由 " + callee);
        }

        Map<Long, String> lineNames = new HashMap<>();
        if (lineId != null) {
            SipLine l = lineMapper.selectById(lineId);
            if (l != null) lineNames.put(lineId, l.getName());
        }
        return toRouteView(route, lineNames, Map.of(scriptId, s.getName()));
    }

    public void deleteRoute(AuthUser user, Long id) {
        if (!user.isAdmin()) {
            throw new BizException(403, "仅系统管理员可删除呼入接待路由");
        }
        InboundRoute r = routeMapper.selectById(id);
        if (r == null || !Objects.equals(r.getTenantId(), user.tenantId())) {
            throw new BizException(404, "呼入路由不存在");
        }
        routeMapper.deleteById(id);
        auditLogService.record(user.tenantId(), user.username(), "INBOUND_ROUTE_DELETE", "inbound_route", String.valueOf(id),
                "删除呼入路由 " + r.getCalleePattern());
    }

    /**
     * Simulate an incoming call matching this route and push it live into「正在呼叫」via voice-runtime.
     */
    public Map<String, Object> simulateInboundCall(AuthUser user, Long routeId, Map<String, Object> body) {
        InboundRoute r = routeMapper.selectById(routeId);
        if (r == null || !Objects.equals(r.getTenantId(), user.tenantId())) {
            throw new BizException(404, "呼入路由不存在");
        }
        if (r.getEnabled() == null || r.getEnabled() == 0) {
            throw new BizException(422, "该呼入路由已停用，请先启用后再发起呼入接待");
        }
        BotScript script = r.getScriptId() != null ? scriptMapper.selectById(r.getScriptId()) : null;
        if (script == null || !Objects.equals(script.getTenantId(), user.tenantId())) {
            throw new BizException(422, "关联接待话术不存在");
        }
        if (script.getEnabled() == null || script.getEnabled() == 0) {
            throw new BizException(422, "关联接待话术已停用，请先启用话术或更换路由话术");
        }
        if (liveCallService.countActiveCallsForUser(user) >= 20) {
            throw new BizException(429, "当前活跃通话路数已达上限，请先挂断部分会话");
        }

        String rawPhone = str(body.get("callerPhone"), "13900139888");
        String phone = PHONE_CLEAN.matcher(rawPhone).replaceAll("");
        if (phone.length() < 5 || phone.length() > 20) {
            throw new BizException(422, "请输入有效主叫号码");
        }
        if (isPhoneBlacklisted(user.tenantId(), phone)) {
            throw new BizException(422, "该主叫号码位于通话黑名单中，已拦截呼入接待");
        }
        String callerName = truncate(str(body.get("callerName"), "呼入咨询客户"), 64);

        DialLead lead = new DialLead();
        lead.setPhone(phone);
        lead.setCustomerName(callerName);
        lead.setVarsJson(toJson(Map.of("name", callerName, "company", "呼入号码 " + r.getCalleePattern())));

        DialTask virtualTask = new DialTask();
        virtualTask.setName("呼入接待 · " + r.getCalleePattern());
        virtualTask.setScriptId(script.getId());
        virtualTask.setLineId(r.getLineId());

        String callUuid = "inb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        LiveCallService.LiveCallState st = liveCallService.registerDialingCall(
                user.tenantId(), user.id(), virtualTask, lead, script.getName(), callUuid, "inbound"
        );

        Map<String, Object> compiledScripts = botScriptService.buildAllCompiledScriptsForRuntime(user.tenantId());
        Object compiledGraph = compiledScripts.get(String.valueOf(script.getId()));
        Map<String, Object> runtimeRes = runtimeClient.startLiveCallSafe(Map.of(
                "callUuid", callUuid,
                "tenantId", user.tenantId(),
                "scriptId", script.getId(),
                "compiledGraph", compiledGraph != null ? compiledGraph : Map.of(),
                "phone", phone,
                "customerName", callerName,
                "autoCustomer", Boolean.TRUE.equals(body.get("autoCustomer")),
                "variables", Map.of("name", callerName, "callee", r.getCalleePattern())
        ));
        if (!Boolean.TRUE.equals(runtimeRes.get("accepted"))) {
            liveCallService.abortFailedDial(st, "语音执行面未连接");
            throw new BizException(502, "语音执行面暂未连接，无法拉起呼入接待会话");
        }
        return liveCallService.toCallView(st);
    }

    /**
     * Accept an unsolicited real inbound WebSocket audio stream from Chitu audiows (/media/ingest),
     * with externalCallId idempotency, multi-tenant line resolution, outbound (ext, peer) fallback,
     * line/tenant concurrency cap, and strict priority route matching.
     */
    public synchronized Map<String, Object> acceptRealInboundWs(String externalCallId, String ext, String peerPhone) {
        String safeExtCallId = str(externalCallId, "");
        String safeExt = str(ext, "");
        String cleanPeer = LiveCallService.normalizePhoneDigits(str(peerPhone, ""));
        if (cleanPeer.isEmpty()) cleanPeer = "未知来电";

        if (!safeExtCallId.isEmpty()) {
            LiveCallService.LiveCallState existing = liveCallService.findActiveByExternalCallId(safeExtCallId);
            if (existing != null) {
                liveCallService.markMediaAttached(existing);
                return buildReusedCallPayload(existing, safeExtCallId, false);
            }
        }

        // Resolve matching SipLine across tenants by wsExt or username first (exact match preferred, then tenant_dn suffix)
        SipLine matchedLine = null;
        if (!safeExt.isEmpty()) {
            List<SipLine> enabledLines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                    .eq(SipLine::getEnabled, 1)
                    .orderByAsc(SipLine::getId));
            List<SipLine> exactMatches = new ArrayList<>();
            List<SipLine> suffixMatches = new ArrayList<>();
            for (SipLine l : enabledLines) {
                if (safeExt.equals(l.getWsExt()) || safeExt.equals(l.getUsername())) {
                    exactMatches.add(l);
                } else if (LiveCallService.extMatches(l.getWsExt(), safeExt)
                        || LiveCallService.extMatches(l.getUsername(), safeExt)) {
                    suffixMatches.add(l);
                }
            }
            if (exactMatches.size() == 1) {
                matchedLine = exactMatches.get(0);
            } else if (exactMatches.size() > 1) {
                return Map.of("accepted", false, "reason", "接入分机匹配到多条线路，请使用带租户前缀的分机号");
            } else if (suffixMatches.size() == 1) {
                matchedLine = suffixMatches.get(0);
            } else if (suffixMatches.size() > 1) {
                return Map.of("accepted", false, "reason", "分机后缀跨租户冲突，请配置完整 wsExt");
            }
        }
        if (matchedLine == null || matchedLine.getTenantId() == null) {
            return Map.of("accepted", false, "reason", "未匹配到已启用的接入线路，无法归属租户");
        }
        Long tenantId = matchedLine.getTenantId();

        // Chitu 11-09 outbound fallback: audiows meta.call_id is FreeSWITCH call_uuid which differs
        // from CRM /open/cti/dial callId; match ringing unattached chitu_ws outbound call by (ext, peer) first.
        if (!"未知来电".equals(cleanPeer)) {
            LiveCallService.LiveCallState matchedOutbound = liveCallService.findRingingOutboundByExtAndPeer(tenantId, safeExt, cleanPeer);
            if (matchedOutbound != null) {
                if (!safeExtCallId.isEmpty()) {
                    liveCallService.addExternalAlias(matchedOutbound, "chitu_ws", safeExtCallId);
                } else {
                    liveCallService.markMediaAttached(matchedOutbound);
                }
                return buildReusedCallPayload(matchedOutbound, safeExtCallId, true);
            }
        }

        int tenantMaxConcurrency = tenantService.getMaxConcurrency(tenantId);
        if (liveCallService.countActiveCallsTotal(tenantId) >= tenantMaxConcurrency) {
            return Map.of("accepted", false, "reason", "当前企业租户并发通话数已达上限（" + tenantMaxConcurrency + " 路）");
        }

        if (!"未知来电".equals(cleanPeer) && isPhoneBlacklisted(tenantId, cleanPeer)) {
            return Map.of("accepted", false, "reason", "主叫命中黑名单");
        }

        if (matchedLine != null) {
            int maxLine = matchedLine.getConcurrencyLimit() == null ? 1 : Math.max(1, matchedLine.getConcurrencyLimit());
            if (liveCallService.countActiveCallsForLine(matchedLine.getId()) >= maxLine) {
                return Map.of("accepted", false, "reason", "该接入线路并发已满");
            }
        }

        List<InboundRoute> routes = routeMapper.selectList(new LambdaQueryWrapper<InboundRoute>()
                .eq(InboundRoute::getTenantId, tenantId)
                .eq(InboundRoute::getEnabled, 1)
                .orderByAsc(InboundRoute::getId));
        InboundRoute matchedRoute = null;
        // Pass 1: exact lineId match
        if (matchedLine != null) {
            for (InboundRoute r : routes) {
                if (Objects.equals(r.getLineId(), matchedLine.getId())) {
                    matchedRoute = r;
                    break;
                }
            }
        }
        // Pass 2: exact calleePattern match
        if (matchedRoute == null && !safeExt.isEmpty()) {
            for (InboundRoute r : routes) {
                if (safeExt.equals(r.getCalleePattern())) {
                    matchedRoute = r;
                    break;
                }
            }
        }
        // Pass 3: wildcard fallback
        if (matchedRoute == null) {
            for (InboundRoute r : routes) {
                if (r.getLineId() == null || "*".equals(r.getCalleePattern())) {
                    matchedRoute = r;
                    break;
                }
            }
        }
        if (matchedRoute == null || matchedRoute.getScriptId() == null) {
            return Map.of("accepted", false, "reason", "未匹配到已启用的呼入接待路由");
        }

        BotScript script = scriptMapper.selectById(matchedRoute.getScriptId());
        if (script == null || script.getEnabled() == null || script.getEnabled() == 0) {
            return Map.of("accepted", false, "reason", "呼入路由关联话术不存在或已停用");
        }
        Map<String, Object> compiledScripts = botScriptService.buildAllCompiledScriptsForRuntime(tenantId);
        Object compiledGraph = compiledScripts.get(String.valueOf(script.getId()));
        if (compiledGraph == null) {
            return Map.of("accepted", false, "reason", "呼入路由话术尚未编译");
        }

        Long ownerId = matchedLine.getOwnerUserId();
        DialLead lead = new DialLead();
        lead.setPhone(cleanPeer);
        lead.setCustomerName("呼入客户");
        lead.setVarsJson(toJson(Map.of("name", "先生/女士", "company", "呼入分机 " + (safeExt.isEmpty() ? matchedRoute.getCalleePattern() : safeExt))));

        DialTask virtualTask = new DialTask();
        virtualTask.setName("实线呼入 · " + matchedRoute.getCalleePattern());
        virtualTask.setScriptId(script.getId());
        virtualTask.setLineId(matchedLine != null ? matchedLine.getId() : matchedRoute.getLineId());

        String callUuid = "inb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        LiveCallService.LiveCallState created = liveCallService.registerDialingCall(
                tenantId, ownerId, virtualTask, lead, script.getName(), callUuid, "inbound", "chitu_ws", safeExtCallId
        );
        liveCallService.markMediaAttached(created);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", true);
        out.put("callUuid", callUuid);
        out.put("externalCallId", safeExtCallId);
        out.put("tenantId", tenantId);
        out.put("scriptId", script.getId());
        out.put("compiledGraph", compiledGraph);
        out.put("phone", cleanPeer);
        out.put("customerName", "呼入客户");
        out.put("voiceCode", matchedLine != null && matchedLine.getVoiceCode() != null ? matchedLine.getVoiceCode() : "xiaoyun");
        out.put("variables", Map.of("name", "先生/女士", "callee", matchedRoute.getCalleePattern()));
        return out;
    }

    private Map<String, Object> buildReusedCallPayload(
            LiveCallService.LiveCallState existing,
            String externalCallId,
            boolean matchedOutbound
    ) {
        Long tenantId = existing.tenantId != null ? existing.tenantId : 1L;
        Map<String, Object> compiledScripts = botScriptService.buildAllCompiledScriptsForRuntime(tenantId);
        Object existingGraph = existing.scriptId != null ? compiledScripts.get(String.valueOf(existing.scriptId)) : null;
        String voiceCode = "xiaoyun";
        if (existing.lineId != null) {
            SipLine line = lineMapper.selectById(existing.lineId);
            if (line != null && line.getVoiceCode() != null && !line.getVoiceCode().isBlank()) {
                voiceCode = line.getVoiceCode();
            }
        }
        Map<String, Object> reuse = new LinkedHashMap<>();
        reuse.put("accepted", true);
        reuse.put("reused", true);
        reuse.put("matchedOutbound", matchedOutbound);
        reuse.put("callUuid", existing.uuid);
        reuse.put("externalCallId", externalCallId);
        reuse.put("tenantId", tenantId);
        reuse.put("scriptId", existing.scriptId);
        if (existingGraph != null) reuse.put("compiledGraph", existingGraph);
        reuse.put("phone", existing.phone);
        reuse.put("customerName", existing.username);
        reuse.put("voiceCode", voiceCode);
        reuse.put("variables", Map.of("name", existing.username));
        return reuse;
    }

    private Map<String, Object> toRouteView(InboundRoute r, Map<Long, String> lineNames, Map<Long, String> scriptNames) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getId());
        m.put("lineId", r.getLineId());
        m.put("lineName", r.getLineId() == null ? "全部线路通用" : lineNames.getOrDefault(r.getLineId(), "线路#" + r.getLineId()));
        m.put("calleePattern", r.getCalleePattern());
        m.put("scriptId", r.getScriptId());
        m.put("scriptName", r.getScriptId() == null ? "未绑定" : scriptNames.getOrDefault(r.getScriptId(), "话术#" + r.getScriptId()));
        m.put("transferTarget", r.getTransferTarget());
        m.put("enabled", r.getEnabled() != null && r.getEnabled() == 1);
        m.put("createdAt", r.getCreatedAt() != null ? r.getCreatedAt().format(DT_FMT) : "");
        return m;
    }

    private Long toLong(Object v) {
        if (v == null) return null;
        if (v instanceof Number n) return n.longValue();
        try {
            String s = String.valueOf(v).trim();
            return s.isEmpty() ? null : Long.parseLong(s);
        } catch (Exception e) {
            return null;
        }
    }

    private String str(Object v, String def) {
        if (v == null) return def;
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private boolean isPhoneBlacklisted(Long tenantId, String phone) {
        LocalDateTime now = LocalDateTime.now();
        for (CallBlacklist b : blacklistMapper.selectList(new LambdaQueryWrapper<CallBlacklist>()
                .eq(CallBlacklist::getTenantId, tenantId)
                .eq(CallBlacklist::getPhone, phone))) {
            if (b.getExpireAt() == null || b.getExpireAt().isAfter(now)) {
                return true;
            }
        }
        return false;
    }

    private boolean toBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if (s.equals("true") || s.equals("1")) return true;
        if (s.equals("false") || s.equals("0")) return false;
        return def;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
