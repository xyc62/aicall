package com.aicall.security;

import com.aicall.common.BizException;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.service.UserQueryService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
public class AuthInterceptor implements HandlerInterceptor {
    private final SessionTokenService tokenService;
    private final UserQueryService userQueryService;
    private final String internalToken;

    public AuthInterceptor(
            SessionTokenService tokenService,
            UserQueryService userQueryService,
            @Value("${aicall.security.internal-token}") String internalToken
    ) {
        this.tokenService = tokenService;
        this.userQueryService = userQueryService;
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
                    && uri.matches("^/api/v1/open/valid-phone/[a-f0-9]{32}$"))) {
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
        AuthContext.set(req, resolved);

        if (handler instanceof HandlerMethod hm) {
            boolean needAdmin = hm.hasMethodAnnotation(RequireAdmin.class)
                    || hm.getBeanType().isAnnotationPresent(RequireAdmin.class);
            if (needAdmin && !resolved.isAdmin()) {
                throw new BizException(403, "需要系统管理员权限");
            }
        }
        return true;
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
                user.getSeatNumber()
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
