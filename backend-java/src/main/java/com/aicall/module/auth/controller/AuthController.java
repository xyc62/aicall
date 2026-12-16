package com.aicall.module.auth.controller;

import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.UserQueryService;
import com.aicall.security.AuthContext;
import com.aicall.security.AuthUser;
import com.aicall.security.SessionTokenService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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

@RestController
@RequestMapping("/api/v1")
public class AuthController {
    private final UserQueryService userQueryService;
    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final PasswordEncoder passwordEncoder;
    private final SessionTokenService tokenService;
    private final AuditLogService auditLogService;
    private final boolean cookieSecure;

    public AuthController(
            UserQueryService userQueryService,
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            PasswordEncoder passwordEncoder,
            SessionTokenService tokenService,
            AuditLogService auditLogService,
            @Value("${aicall.security.cookie-secure:false}") boolean cookieSecure
    ) {
        this.userQueryService = userQueryService;
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.passwordEncoder = passwordEncoder;
        this.tokenService = tokenService;
        this.auditLogService = auditLogService;
        this.cookieSecure = cookieSecure;
    }

    public record LoginReq(@NotBlank String username, @NotBlank String password) {}

    @GetMapping("/health")
    public R<Map<String, Object>> health() {
        return R.ok(Map.of("service", "aicall-control-plane", "status", "UP", "ts", LocalDateTime.now().toString()));
    }

    @PostMapping("/auth/login")
    public R<Map<String, Object>> login(@Valid @RequestBody LoginReq req, HttpServletResponse res) {
        String uname = req.username().trim();
        SysUser user = userQueryService.findByUsername(uname);
        if (user == null || user.getEnabled() == null || user.getEnabled() == 0
                || !passwordEncoder.matches(req.password(), user.getPasswordHash())) {
            throw new BizException(401, "账号或密码错误，或账号已停用");
        }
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
        auditLogService.record(user.getUsername(), "LOGIN", "user", String.valueOf(user.getId()), "账号登录");

        // HttpOnly Cookie only — never leak session token in JSON body
        return R.ok(buildMePayload(new AuthUser(
                user.getId(), user.getTenantId(), user.getUsername(),
                user.getDisplayName(), user.getRole(), user.getSeatNumber())));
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
            auditLogService.record(u.username(), "LOGOUT", "user", String.valueOf(u.id()), "退出登录并吊销会话");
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
        List<SipLine> lines = u.isAdmin()
                ? lineMapper.selectList(new LambdaQueryWrapper<SipLine>().orderByAsc(SipLine::getId))
                : lineMapper.selectList(new LambdaQueryWrapper<SipLine>()
                        .eq(SipLine::getOwnerUserId, u.id())
                        .orderByAsc(SipLine::getId));
        List<Map<String, Object>> lineList = lines.stream().map(l -> Map.<String, Object>of(
                "id", l.getId(),
                "name", l.getName(),
                "enabled", l.getEnabled() != null && l.getEnabled() == 1,
                "mediaTransport", l.getMediaTransport()
        )).toList();

        List<String> modules = u.isAdmin()
                ? List.of("workbench", "crm", "admin")
                : List.of("workbench", "crm");

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", u.id());
        map.put("username", u.username());
        map.put("displayName", u.displayName().isBlank() ? u.username() : u.displayName());
        map.put("role", u.role());
        map.put("isAdmin", u.isAdmin());
        map.put("seatNumber", u.seatNumber());
        map.put("modules", modules);
        map.put("lines", lineList);
        return map;
    }
}
