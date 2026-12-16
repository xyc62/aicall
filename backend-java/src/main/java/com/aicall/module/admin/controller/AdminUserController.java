package com.aicall.module.admin.controller;

import com.aicall.bridge.InfraSyncService;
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
import com.aicall.security.RequireAdmin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/admin/users")
@RequireAdmin
public class AdminUserController {
    private static final Pattern USERNAME_RE = Pattern.compile("^[A-Za-z0-9_.\\-@]{2,64}$");
    private static final Pattern MOBILE_RE = Pattern.compile("^1[3-9]\\d{9}$");
    private static final Set<String> VALID_LEVELS = Set.of("A", "B", "C", "D");

    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final UserQueryService userQueryService;
    private final PasswordEncoder passwordEncoder;
    private final InfraSyncService infraSyncService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public AdminUserController(
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            UserQueryService userQueryService,
            PasswordEncoder passwordEncoder,
            InfraSyncService infraSyncService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper
    ) {
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.userQueryService = userQueryService;
        this.passwordEncoder = passwordEncoder;
        this.infraSyncService = infraSyncService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    public record CreateUserReq(
            @NotBlank String username,
            @NotBlank @Size(min = 6, max = 64) String password,
            String displayName,
            String role,
            String seatNumber,
            String mobile,
            Boolean pushEnabled,
            List<String> pushLevels
    ) {}

    public record UpdateUserReq(
            String displayName,
            String role,
            Boolean enabled,
            String seatNumber,
            String mobile,
            Boolean pushEnabled,
            List<String> pushLevels
    ) {}

    public record ResetPwdReq(@NotBlank @Size(min = 6, max = 64) String password) {}

    @GetMapping
    public R<List<Map<String, Object>>> list() {
        List<SysUser> users = userMapper.selectList(new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getId));
        List<SipLine> lines = lineMapper.selectList(null);
        Map<Long, List<Map<String, Object>>> byOwner = new HashMap<>();
        for (SipLine l : lines) {
            if (l.getOwnerUserId() != null) {
                byOwner.computeIfAbsent(l.getOwnerUserId(), k -> new ArrayList<>())
                        .add(Map.of("id", l.getId(), "name", l.getName()));
            }
        }
        return R.ok(users.stream().map(u -> toPublic(u, byOwner.getOrDefault(u.getId(), List.of()))).toList());
    }

    @PostMapping
    public R<Map<String, Object>> create(@Valid @RequestBody CreateUserReq req, HttpServletRequest httpReq) {
        String uname = req.username().trim();
        if (!USERNAME_RE.matcher(uname).matches()) {
            throw new BizException(422, "用户名仅允许字母/数字/._-@，长度 2-64");
        }
        if (userQueryService.findByUsername(uname) != null) {
            throw new BizException(409, "用户名已存在: " + uname);
        }
        String role = normalizeRole(req.role());
        String mobile = normalizeMobile(req.mobile());
        String levelsJson = serializeLevels(req.pushLevels());

        SysUser u = new SysUser();
        u.setTenantId(1L);
        u.setUsername(uname);
        u.setDisplayName(req.displayName() == null || req.displayName().isBlank() ? uname : req.displayName().trim());
        u.setRole(role);
        u.setPasswordHash(passwordEncoder.encode(req.password()));
        u.setEnabled(1);
        u.setTokenVersion(1);
        u.setSeatNumber(req.seatNumber() == null ? "" : req.seatNumber().trim());
        u.setMobile(mobile);
        u.setPushEnabled(Boolean.TRUE.equals(req.pushEnabled()) ? 1 : 0);
        u.setPushLevels(levelsJson);
        u.setCreatedAt(LocalDateTime.now());
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.insert(u);

        auditLogService.record(AuthContext.get(httpReq).username(), "USER_CREATE", "user",
                String.valueOf(u.getId()), "新增账号 " + uname + " (" + role + ")");
        return R.ok(toPublic(u, List.of()));
    }

    @PutMapping("/{id}")
    public R<Map<String, Object>> update(@PathVariable Long id, @RequestBody UpdateUserReq req, HttpServletRequest httpReq) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "账号不存在");

        boolean disabling = Boolean.FALSE.equals(req.enabled());
        boolean demoting = req.role() != null && !"ADMIN".equalsIgnoreCase(req.role());
        if ("ADMIN".equalsIgnoreCase(u.getRole()) && (disabling || demoting)) {
            long otherAdmins = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getRole, "ADMIN")
                    .eq(SysUser::getEnabled, 1)
                    .ne(SysUser::getId, id));
            if (otherAdmins == 0) {
                throw new BizException(422, "系统至少须保留一名启用状态的管理员");
            }
        }

        if (req.displayName() != null && !req.displayName().isBlank()) u.setDisplayName(req.displayName().trim());
        if (req.role() != null) u.setRole(normalizeRole(req.role()));
        if (req.enabled() != null) u.setEnabled(req.enabled() ? 1 : 0);
        if (req.seatNumber() != null) u.setSeatNumber(req.seatNumber().trim());
        if (req.mobile() != null) u.setMobile(normalizeMobile(req.mobile()));
        if (req.pushEnabled() != null) u.setPushEnabled(req.pushEnabled() ? 1 : 0);
        if (req.pushLevels() != null) u.setPushLevels(serializeLevels(req.pushLevels()));
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.updateById(u);
        userQueryService.evictUser(id);

        auditLogService.record(AuthContext.get(httpReq).username(), "USER_UPDATE", "user",
                String.valueOf(id), "更新账号 " + u.getUsername());
        List<Map<String, Object>> bound = lineMapper.selectList(
                new LambdaQueryWrapper<SipLine>().eq(SipLine::getOwnerUserId, id))
                .stream().map(l -> Map.<String, Object>of("id", l.getId(), "name", l.getName())).toList();
        return R.ok(toPublic(u, bound));
    }

    @PostMapping("/{id}/reset-password")
    public R<Void> resetPassword(@PathVariable Long id, @Valid @RequestBody ResetPwdReq req, HttpServletRequest httpReq) {
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "账号不存在");
        u.setPasswordHash(passwordEncoder.encode(req.password()));
        // Bump tokenVersion to immediately revoke existing sessions
        u.setTokenVersion((u.getTokenVersion() == null ? 1 : u.getTokenVersion()) + 1);
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.updateById(u);
        userQueryService.evictUser(id);
        auditLogService.record(AuthContext.get(httpReq).username(), "USER_RESET_PWD", "user",
                String.valueOf(id), "重置密码并吊销旧会话: " + u.getUsername());
        return R.ok();
    }

    @DeleteMapping("/{id}")
    @Transactional
    public R<Void> delete(@PathVariable Long id, HttpServletRequest httpReq) {
        AuthUser current = AuthContext.get(httpReq);
        if (Objects.equals(current.id(), id)) {
            throw new BizException(422, "不能删除当前正在登录的账号");
        }
        SysUser u = userMapper.selectById(id);
        if (u == null) throw new BizException(404, "账号不存在");
        if ("ADMIN".equalsIgnoreCase(u.getRole())) {
            long otherEnabledAdmins = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getRole, "ADMIN")
                    .eq(SysUser::getEnabled, 1)
                    .ne(SysUser::getId, id));
            if (otherEnabledAdmins == 0) {
                throw new BizException(422, "不能删除最后一名启用状态的系统管理员");
            }
        }
        int unbound = lineMapper.update(null, new LambdaUpdateWrapper<SipLine>()
                .eq(SipLine::getOwnerUserId, id)
                .set(SipLine::getOwnerUserId, null));
        userMapper.deleteById(id);
        userQueryService.evictUser(id);
        if (unbound > 0) {
            infraSyncService.syncAll();
        }
        auditLogService.record(current.username(), "USER_DELETE", "user",
                String.valueOf(id), "删除账号并解绑 " + unbound + " 条线路: " + u.getUsername());
        return R.ok();
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) return "EMPLOYEE";
        String up = role.trim().toUpperCase(Locale.ROOT);
        if (!up.equals("ADMIN") && !up.equals("EMPLOYEE")) {
            throw new BizException(422, "角色仅支持 ADMIN 或 EMPLOYEE");
        }
        return up;
    }

    private String normalizeMobile(String mobile) {
        if (mobile == null || mobile.isBlank()) return "";
        String cleaned = mobile.trim().replace("+86", "").replaceAll("[\\s\\-]", "");
        if (!MOBILE_RE.matcher(cleaned).matches()) {
            throw new BizException(422, "手机号格式不正确（须为 11 位中国大陆手机号）");
        }
        return cleaned;
    }

    private String serializeLevels(List<String> levels) {
        if (levels == null) return "[]";
        List<String> clean = new ArrayList<>();
        for (String lv : levels) {
            String up = lv == null ? "" : lv.trim().toUpperCase(Locale.ROOT);
            if (!VALID_LEVELS.contains(up)) {
                throw new BizException(422, "非法推送意向等级: " + lv);
            }
            if (!clean.contains(up)) clean.add(up);
        }
        try {
            return objectMapper.writeValueAsString(clean);
        } catch (Exception e) {
            return "[]";
        }
    }

    private Map<String, Object> toPublic(SysUser u, List<Map<String, Object>> lines) {
        List<String> levels;
        try {
            levels = objectMapper.readValue(u.getPushLevels() == null ? "[]" : u.getPushLevels(), new TypeReference<>() {});
        } catch (Exception e) {
            levels = List.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.getId());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("role", u.getRole());
        m.put("enabled", u.getEnabled() != null && u.getEnabled() == 1);
        m.put("seatNumber", u.getSeatNumber());
        m.put("mobile", u.getMobile());
        m.put("pushEnabled", u.getPushEnabled() != null && u.getPushEnabled() == 1);
        m.put("pushLevels", levels);
        m.put("lines", lines);
        m.put("lastLoginAt", u.getLastLoginAt());
        m.put("createdAt", u.getCreatedAt());
        return m;
    }
}
