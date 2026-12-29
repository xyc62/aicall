package com.aicall.security;

import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.admin.service.UserQueryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.regex.Pattern;

@Component
public class AuthInterceptor implements HandlerInterceptor {
    private final SessionTokenService tokenService;
    private final UserQueryService userQueryService;
    private final TenantService tenantService;
    private final ObjectMapper objectMapper;
    private final String internalToken;

    public AuthInterceptor(
            SessionTokenService tokenService,
            UserQueryService userQueryService,
            TenantService tenantService,
            ObjectMapper objectMapper,
            @Value("${aicall.security.internal-token}") String internalToken
    ) {
        this.tokenService = tokenService;
        this.userQueryService = userQueryService;
        this.tenantService = tenantService;
        this.objectMapper = objectMapper;
        this.internalToken = internalToken;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) {
        if ("OPTIONS".equalsIgnoreCase(req.getMethod())) {
            return true;
        }
        res.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");

        String uri = req.getRequestURI();
        if (uri.startsWith("/internal/")) {
            String headerToken = req.getHeader("X-Internal-Token");
            if (headerToken == null || !MessageDigest.isEqual(
                    headerToken.getBytes(StandardCharsets.UTF_8),
                    internalToken.getBytes(StandardCharsets.UTF_8))) {
                throw new BizException(401, "内部服务令牌无效");
            }
            return true;
        }

        if (uri.equals("/api/v1/auth/login")
                || uri.equals("/api/v1/health")
                || ("POST".equalsIgnoreCase(req.getMethod())
                    && (uri.matches("^/api/v1/open/valid-phone/[a-f0-9]{32}$")
                        || uri.equals("/api/v1/webhook/chitu/events")))) {
            return true;
        }

        AuthUser resolved = resolveUser(req);
        if (uri.equals("/api/v1/auth/logout")) {
            if (resolved != null) {
                AuthContext.set(req, resolved);
            }
            return true;
        }

        if (resolved == null) {
            throw new BizException(401, "未登录或会话已过期");
        }
        if (resolved.isSuperAdmin()) {
            resolved = applySuperAdminTenantOverride(req, resolved);
        } else {
            SysTenant tenant = tenantService.findByIdCached(resolved.tenantId());
            if (!tenantService.isTenantActive(tenant)) {
                throw new BizException(403, "所属企业已停用或服务已到期，请联系平台管理员");
            }
        }
        AuthContext.set(req, resolved);

        if (handler instanceof HandlerMethod hm) {
            boolean needSuperAdmin = hm.hasMethodAnnotation(RequireSuperAdmin.class)
                    || hm.getBeanType().isAnnotationPresent(RequireSuperAdmin.class);
            if (needSuperAdmin && !resolved.isSuperAdmin()) {
                throw new BizException(403, "需要平台超级管理员权限");
            }
            boolean needAdmin = hm.hasMethodAnnotation(RequireAdmin.class)
                    || hm.getBeanType().isAnnotationPresent(RequireAdmin.class);
            if (needAdmin && !resolved.isAdmin()) {
                throw new BizException(403, "需要管理员权限");
            }
        }
        if (!resolved.isSuperAdmin() && resolved.allowedMenus() != null) {
            checkMenuAccess(req, req.getMethod(), resolved);
        }
        return true;
    }

    private static final String ADMIN_USERS = "/api/v1/admin/users";
    private static final String ADMIN_LINES = "/api/v1/admin/lines";
    private static final String ADMIN_VOICES = "/api/v1/admin/voices";
    private static final String ADMIN_BLACKLIST = "/api/v1/admin/blacklist";

    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();
    private static final Pattern MATRIX_PARAM_RE = Pattern.compile("(?i)(;|%3b)[^/]*");

    /**
     * 后端目录鉴权：已分配目录（allowedMenus 非 null）的非超管账号，只能访问其目录对应的管理接口。
     * 按 Spring 路由模式（而非原始 URI）匹配。
     */
    private void checkMenuAccess(HttpServletRequest req, String method, AuthUser resolved) {
        String pattern = resolveRoutePattern(req);
        boolean allowed;
        if (pattern.equals(ADMIN_USERS)) {
            if ("GET".equalsIgnoreCase(method)) {
                // 线路管理页需要读取坐席列表供筛选，因此 /admin/lines 也可访问
                allowed = resolved.hasAnyMenuAccess("/admin/users", "/admin/lines");
            } else {
                allowed = resolved.hasMenuAccess("/admin/users");
            }
        } else if (PATH_MATCHER.match(ADMIN_USERS + "/**", pattern)) {
            allowed = resolved.hasMenuAccess("/admin/users");
        } else if (pattern.equals(ADMIN_LINES) || PATH_MATCHER.match(ADMIN_LINES + "/**", pattern)
                || pattern.equals("/api/v1/lines/{id}/power")
                || PATH_MATCHER.match("/api/v1/lines/**", pattern)) {
            allowed = resolved.hasMenuAccess("/admin/lines");
        } else if (pattern.equals(ADMIN_VOICES) || PATH_MATCHER.match(ADMIN_VOICES + "/**", pattern)) {
            allowed = resolved.hasMenuAccess("/admin/voices");
        } else if (pattern.equals(ADMIN_BLACKLIST) || PATH_MATCHER.match(ADMIN_BLACKLIST + "/**", pattern)
                || ("GET".equalsIgnoreCase(method) && pattern.equals("/api/v1/blacklist"))) {
            allowed = resolved.hasAnyMenuAccess("/admin/blacklist", "/dialcenter/callblackmanage");
        } else if ("PUT".equalsIgnoreCase(method) && pattern.equals("/api/v1/shield/custom-words")) {
            allowed = resolved.hasAnyMenuAccess("/admin/shield", "/dialcenter/dayshieldmanage");
        } else {
            return;
        }
        if (!allowed) {
            throw new BizException(403, "当前账号无权访问该操作目录");
        }
    }

    /**
     * 取得用于鉴权的路由模式。严禁直接用原始 getRequestURI() 做匹配：
     * Spring 路由会忽略矩阵参数（如 /api/v1/admin/voices;x=1 仍命中 voices 处理器），裸字符串比较可被绕过。
     * 优先使用 HandlerMapping 解析出的最佳匹配模式；拿不到时才剥离矩阵参数与尾斜杠兜底。
     */
    private static String resolveRoutePattern(HttpServletRequest req) {
        Object best = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (best != null && !best.toString().isBlank()) {
            return best.toString();
        }
        String uri = req.getRequestURI();
        String ctx = req.getContextPath();
        if (ctx != null && !ctx.isEmpty() && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        // 同时处理未解码的 %3B（即 ';'）
        uri = MATRIX_PARAM_RE.matcher(uri).replaceAll("");
        while (uri.length() > 1 && uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        return uri;
    }

    /**
     * Only ever called for a SUPER_ADMIN (see preHandle), so the query parameter below is out of reach for every
     * other role.
     */
    private AuthUser applySuperAdminTenantOverride(HttpServletRequest req, AuthUser resolved) {
        String rawTenantId = req.getHeader("X-Tenant-Id");
        if ((rawTenantId == null || rawTenantId.isBlank())
                && ("GET".equalsIgnoreCase(req.getMethod()) || "HEAD".equalsIgnoreCase(req.getMethod()))) {
            // An <audio src>, a download link or a window opened by the browser cannot carry a custom header, so
            // the same switch is accepted as a query parameter on safe read-only requests. The header always wins.
            rawTenantId = req.getParameter("tenantId");
        }
        if (rawTenantId == null || rawTenantId.isBlank()) {
            return resolved;
        }
        try {
            long targetTenantId = Long.parseLong(rawTenantId.trim());
            if (targetTenantId <= 0 || targetTenantId == resolved.tenantId()) {
                return resolved;
            }
            SysTenant target = tenantService.findByIdCached(targetTenantId);
            if (target == null) {
                return resolved;
            }
            return new AuthUser(
                    resolved.id(),
                    targetTenantId,
                    resolved.username(),
                    resolved.displayName(),
                    resolved.role(),
                    resolved.seatNumber()
            );
        } catch (NumberFormatException ignored) {
            return resolved;
        }
    }

    private AuthUser resolveUser(HttpServletRequest req) {
        String rawToken = extractToken(req);
        SessionTokenService.ParsedToken parsed = tokenService.verify(rawToken);
        if (parsed == null) return null;

        SysUser user = userQueryService.findByIdCached(parsed.userId());
        if (user == null || user.getEnabled() == null || user.getEnabled() == 0) {
            return null;
        }
        int currentVer = user.getTokenVersion() == null ? 1 : user.getTokenVersion();
        if (parsed.tokenVersion() != currentVer) {
            return null;
        }
        return new AuthUser(
                user.getId(),
                user.getTenantId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getRole(),
                user.getSeatNumber(),
                MenuRegistry.parseAllowedMenus(user.getAllowedMenus(), objectMapper)
        );
    }

    private String extractToken(HttpServletRequest req) {
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (SessionTokenService.COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue();
                }
            }
        }
        String auth = req.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            return auth.substring(7).trim();
        }
        return null;
    }
}
