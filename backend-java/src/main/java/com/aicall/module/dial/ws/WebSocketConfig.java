package com.aicall.module.dial.ws;

import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.admin.service.UserQueryService;
import com.aicall.security.AuthUser;
import com.aicall.security.SessionTokenService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Arrays;
import java.util.Map;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {
    private final CallWebSocketHandler callWsHandler;
    private final SessionTokenService tokenService;
    private final UserQueryService userQueryService;
    private final TenantService tenantService;
    private final String[] allowedOriginPatterns;

    public WebSocketConfig(
            CallWebSocketHandler callWsHandler,
            SessionTokenService tokenService,
            UserQueryService userQueryService,
            TenantService tenantService,
            @Value("${aicall.cors.allowed-origins:http://127.0.0.1:5173,http://localhost:5173}") String allowedOrigins
    ) {
        this.callWsHandler = callWsHandler;
        this.tokenService = tokenService;
        this.userQueryService = userQueryService;
        this.tenantService = tenantService;
        String[] parsed = Arrays.stream(allowedOrigins.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toArray(String[]::new);
        this.allowedOriginPatterns = parsed.length > 0 ? parsed : new String[]{"http://127.0.0.1:*", "http://localhost:*"};
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(callWsHandler, "/ws/calls")
                .addInterceptors(new CookieAuthHandshakeInterceptor())
                .setAllowedOriginPatterns(allowedOriginPatterns);
    }

    private class CookieAuthHandshakeInterceptor implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(
                ServerHttpRequest request,
                ServerHttpResponse response,
                WebSocketHandler wsHandler,
                Map<String, Object> attributes
        ) {
            if (!(request instanceof ServletServerHttpRequest servletReq)) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            HttpServletRequest httpReq = servletReq.getServletRequest();
            String rawToken = extractCookieToken(httpReq);
            SessionTokenService.ParsedToken parsed = tokenService.verify(rawToken);
            if (parsed == null) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            SysUser user = userQueryService.findByIdCached(parsed.userId());
            if (user == null || user.getEnabled() == null || user.getEnabled() == 0) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            int currentVer = user.getTokenVersion() == null ? 1 : user.getTokenVersion();
            if (parsed.tokenVersion() != currentVer) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            if (!"SUPER_ADMIN".equalsIgnoreCase(user.getRole())) {
                SysTenant tenant = tenantService.findByIdCached(user.getTenantId());
                if (!tenantService.isTenantActive(tenant)) {
                    response.setStatusCode(HttpStatus.FORBIDDEN);
                    return false;
                }
            }
            attributes.put(CallWebSocketHandler.ATTR_AUTH_USER, new AuthUser(
                    user.getId(),
                    user.getTenantId(),
                    user.getUsername(),
                    user.getDisplayName(),
                    user.getRole(),
                    user.getSeatNumber()
            ));
            return true;
        }

        @Override
        public void afterHandshake(
                ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler, Exception exception
        ) {}

        private String extractCookieToken(HttpServletRequest req) {
            Cookie[] cookies = req.getCookies();
            if (cookies == null) return null;
            for (Cookie c : cookies) {
                if (SessionTokenService.COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue();
                }
            }
            return null;
        }
    }
}
