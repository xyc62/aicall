package com.aicall.module.auth.controller;

import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.admin.service.UserQueryService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.MenuRegistry;
import com.aicall.security.SessionTokenService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private static final int MAX_FAILS_PER_ACCOUNT = 5;
    private static final int MAX_FAILS_PER_IP = 20;

    private final Cache<String, AtomicInteger> loginFailCache = Caffeine.newBuilder()
            .expireAfterWrite(15, TimeUnit.MINUTES)
            .maximumSize(10_000)
            .build();

    private final UserQueryService userQueryService;
    private final TenantService tenantService;
    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionTokenService tokenService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    private final boolean cookieSecure;

    public AuthController(
            UserQueryService userQueryService,
            TenantService tenantService,
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            PasswordEncoder passwordEncoder,
            SessionTokenService tokenService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            @Value("${aicall.security.cookie-secure:false}") boolean cookieSecure
    ) {
        this.userQueryService = userQueryService;
        this.tenantService = tenantService;
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.cookieSecure = cookieSecure;
    }

    public record LoginReq(@NotBlank String username, @NotBlank String password) {}

    @GetMapping("/health")
    public R<Map<String, Object>> health() {
        return R.ok(Map.of("service", "aicall-control-plane", "status", "UP", "ts", LocalDateTime.now().toString()));
    }

    @PostMapping("/auth/login")
    public R<Map<String, Object>> login(@Valid @RequestBody LoginReq req, HttpServletRequest httpReq, HttpServletResponse res) {
        String uname = req.username().trim();
        String accountKey = "acct:" + uname.toLowerCase(Locale.ROOT);
        String ipKey = "ip:" + resolveClientIp(httpReq);
        checkLoginRateLimit(accountKey, ipKey);

        // 用户名按企业内唯一；重名时可用「用户名@企业编码」指定企业
        String loginName = uname;
        Long tenantFilter = null;
        int at = uname.lastIndexOf('@');
        if (at > 0 && at < uname.length() - 1) {
            SysTenant hinted = tenantService.findByCode(uname.substring(at + 1));
            if (hinted != null) {
                tenantFilter = hinted.getId();
                loginName = uname.substring(0, at);
            }
        }
        final Long tenantFilterFinal = tenantFilter;
        List<SysUser> candidates;
        if (tenantFilterFinal != null) {
            // 新建用户的登录名已带企业编码后缀，优先按完整用户名在该企业内精确匹配
            SysUser exact = userQueryService.findByUsernameInTenant(tenantFilterFinal, uname);
            if (exact != null) {
                candidates = List.of(exact);
            } else {
                candidates = userQueryService.findAllByUsername(loginName).stream()
                        .filter(c -> tenantFilterFinal.equals(c.getTenantId())).toList();
            }
        } else {
            candidates = userQueryService.findAllByUsername(loginName);
        }
        if (candidates.size() > 1) {
            throw new BizException(409, "该用户名在多个企业存在，请使用「用户名@企业编码」登录");
        }
        SysUser user = candidates.isEmpty() ? null : candidates.get(0);
        if (user == null || user.getEnabled() == null || user.getEnabled() == 0
                || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            recordLoginFailure(accountKey, ipKey);
            throw new BizException(401, "账号或密码错误，或账号已停用");
        }
        if (!"SUPER_ADMIN".equalsIgnoreCase(user.getRole())) {
            SysTenant tenant = tenantService.findByIdCached(user.getTenantId());
            if (!tenantService.isTenantActive(tenant)) {
                throw new BizException(403, "所属企业已停用或服务已到期，请联系平台管理员");
            }
        }
        loginFailCache.invalidate(accountKey);
        int ver = user.getTokenVersion() == null ? 1 : user.getTokenVersion();
        String token = tokenService.sign(user.getId(), user.getUsername(), user.getRole(), ver);
        ResponseCookie cookie = ResponseCookie.from(SessionTokenService.COOKIE_NAME, token)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path("/")
                .maxAge(Duration.ofSeconds(tokenService.getTtlSeconds()))
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());

        user.setLastLoginAt(LocalDateTime.now());
        user.setUpdatedAt(LocalDateTime.now());
        userMapper.updateById(user);
        userQueryService.evictUser(user.getId());
        auditLogService.record(user.getTenantId(), user.getUsername(), "LOGIN", "user", String.valueOf(user.getId()), "账号登录");

        // HttpOnly Cookie only — never leak session token in JSON body
        return R.ok(buildMePayload(new AuthUser(
                user.getId(), user.getTenantId(), user.getUsername(),
                user.getDisplayName(), user.getRole(), user.getSeatNumber(),
                MenuRegistry.parseAllowedMenus(user.getAllowedMenus(), objectMapper))));
    }

    @PostMapping("/auth/logout")
    public R<Void> logout(HttpServletRequest req, HttpServletResponse res) {
        AuthUser u = AuthContext.get(req);
        if (u != null) {
            SysUser entity = userMapper.selectById(u.id());
            if (entity != null) {
                entity.setTokenVersion((entity.getTokenVersion() == null ? 1 : entity.getTokenVersion()) + 1);
                entity.setUpdatedAt(LocalDateTime.now());
                userMapper.updateById(entity);
                userQueryService.evictUser(u.id());
            }
            auditLogService.record(u.tenantId(), u.username(), "LOGOUT", "user", String.valueOf(u.id()), "退出登录并吊销会话");
        }
        ResponseCookie cookie = ResponseCookie.from(SessionTokenService.COOKIE_NAME, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path("/")
                .maxAge(0)
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return R.ok();
    }

    @GetMapping("/auth/me")
    public R<Map<String, Object>> me(HttpServletRequest req) {
        AuthUser u = AuthContext.get(req);
        return R.ok(buildMePayload(u));
    }

    private Map<String, Object> buildMePayload(AuthUser u) {
        List<SipLine> lines;
        if (u.isSuperAdmin()) {
            lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId));
        } else if (u.isTenantAdmin()) {
            lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                    .eq(SipLine::getTenantId, u.tenantId())
                    .orderByAsc(SipLine::getId));
        } else {
            lines = lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                    .eq(SipLine::getTenantId, u.tenantId())
                    .eq(SipLine::getOwnerUserId, u.id())
                    .orderByAsc(SipLine::getId));
        }
        List<Map<String, Object>> lineList = lines.stream().map(l -> Map.<String, Object>of(
                "id", l.getId(),
                "name", l.getName(),
                "enabled", l.getEnabled() != null && l.getEnabled() == 1,
                "mediaTransport", l.getMediaTransport()
        )).toList();

        List<String> modules = MenuRegistry.resolveModules(u);

        SysTenant tenant = tenantService.findByIdCached(u.tenantId());
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", u.id());
        map.put("tenantId", u.tenantId());
        map.put("tenantName", tenant == null ? "" : tenant.getName());
        map.put("username", u.username());
        map.put("displayName", u.displayName().isBlank() ? u.username() : u.displayName());
        map.put("role", u.role());
        map.put("isAdmin", u.isAdmin());
        map.put("isSuperAdmin", u.isSuperAdmin());
        map.put("isTenantAdmin", u.isTenantAdmin());
        map.put("seatNumber", u.seatNumber());
        map.put("modules", modules);
        map.put("allowedMenus", u.isSuperAdmin() ? null : u.allowedMenus());
        map.put("lines", lineList);
        return map;
    }

    private void checkLoginRateLimit(String accountKey, String ipKey) {
        AtomicInteger acctFails = loginFailCache.getIfPresent(accountKey);
        if (acctFails != null && acctFails.get() >= MAX_FAILS_PER_ACCOUNT) {
            throw new BizException(429, "该账号连续登录失败次数过多，请 15 分钟后再试");
        }
        AtomicInteger ipFails = loginFailCache.getIfPresent(ipKey);
        if (ipFails != null && ipFails.get() >= MAX_FAILS_PER_IP) {
            throw new BizException(429, "当前 IP 登录失败次数过多，请 15 分钟后再试");
        }
    }

    private void recordLoginFailure(String accountKey, String ipKey) {
        loginFailCache.get(accountKey, k -> new AtomicInteger(0)).incrementAndGet();
        loginFailCache.get(ipKey, k -> new AtomicInteger(0)).incrementAndGet();
    }

    private String resolveClientIp(HttpServletRequest req) {
        if (req == null) return "unknown";
        String realIp = req.getHeader("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        String remote = req.getRemoteAddr();
        return remote == null || remote.isBlank() ? "unknown" : remote.trim();
    }
}
