package com.aicall.module.admin.controller;

import com.aicall.bridge.InfraSyncService;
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
    private final TenantService tenantService;
    private final PasswordEncoder passwordEncoder;
    private final InfraSyncService infraSyncService;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;

    public AdminUserController(
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            UserQueryService userQueryService,
            TenantService tenantService,
            PasswordEncoder passwordEncoder,
            InfraSyncService infraSyncService,
            AuditLogService auditLogService,
            ObjectMapper objectMapper
    ) {
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.userQueryService = userQueryService;
        this.tenantService = tenantService;
        this.passwordEncoder = passwordEncoder;
        this.infraSyncService = infraSyncService;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
    }

    public record CreateUserReq(
            Long tenantId,
            @NotBlank String username,
            @NotBlank @Size(min = 6, max = 64) String password,
            String displayName,
            String role,
            String seatNumber,
            String mobile,
            Boolean pushEnabled,
            List<String> pushLevels,
            List<String> allowedMenus
    ) {}

    public record UpdateUserReq(
            String displayName,
            String role,
            Boolean enabled,
            String seatNumber,
            String mobile,
            Boolean pushEnabled,
            List<String> pushLevels,
            List<String> allowedMenus,
            Boolean resetAllowedMenus
    ) {}

    public record ResetPwdReq(@NotBlank @Size(min = 6, max = 64) String password) {}

    @GetMapping
    public R<List<Map<String, Object>>> list(
            @RequestParam(required = false) Long tenantId,
            HttpServletRequest httpReq
    ) {
        AuthUser actor = AuthContext.get(httpReq);
        Long filterTenantId = actor.isSuperAdmin() ? tenantId : actor.tenantId();

        LambdaQueryWrapper<SysUser> qw = new LambdaQueryWrapper<SysUser>().orderByAsc(SysUser::getId);
        if (filterTenantId != null) {
            qw.eq(SysUser::getTenantId, filterTenantId);
        }
        List<SysUser> users = userMapper.selectList(qw);

        LambdaQueryWrapper<SipLine> lqw = new LambdaQueryWrapper<>();
        if (filterTenantId != null) {
            lqw.eq(SipLine::getTenantId, filterTenantId);
        }
        List<SipLine> lines = lineMapper.selectList(lqw);
        Map<Long, List<Map<String, Object>>> byOwner = new HashMap<>();
        for (SipLine l : lines) {
            if (l.getOwnerUserId() != null) {
                byOwner.computeIfAbsent(l.getOwnerUserId(), k -> new ArrayList<>())
                        .add(Map.of("id", l.getId(), "name", l.getName()));
            }
        }
        Map<Long, SysTenant> tenantMap = tenantService.mapAll();
        return R.ok(users.stream().map(u -> toPublic(
                u,
                byOwner.getOrDefault(u.getId(), List.of()),
                tenantMap.get(u.getTenantId())
        )).toList());
    }

    @PostMapping
    public R<Map<String, Object>> create(@Valid @RequestBody CreateUserReq req, HttpServletRequest httpReq) {
        AuthUser actor = AuthContext.get(httpReq);
        if (!actor.isSuperAdmin() && req.allowedMenus() != null) {
            throw new BizException(403, "仅平台超级管理员可配置账号操作目录");
        }
        Long targetTenantId = actor.isSuperAdmin()
                ? (req.tenantId() == null ? actor.tenantId() : req.tenantId())
                : actor.tenantId();

        SysTenant tenant = tenantService.findByIdCached(targetTenantId);
        if (tenant == null) {
            throw new BizException(404, "目标企业租户不存在");
        }
        if (!actor.isSuperAdmin() && tenant.getMaxUsers() != null && tenant.getMaxUsers() > 0) {
            long currentCount = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getTenantId, targetTenantId));
            if (currentCount >= tenant.getMaxUsers()) {
                throw new BizException(422, "企业账号数已达上限（最多 " + tenant.getMaxUsers() + " 人），请联系平台管理员扩容");
            }
        }

        String uname = req.username().trim();
        if (!USERNAME_RE.matcher(uname).matches()) {
            throw new BizException(422, "用户名仅允许字母/数字/._-@，长度 2-64");
        }
        // 自动附加企业编码后缀，保证登录名全平台可直接唯一定位（如 zhangsan@t001）
        String tenantSuffix = "@" + tenant.getCode();
        if (!uname.endsWith(tenantSuffix)) {
            uname = uname + tenantSuffix;
        }
        if (uname.length() > 64) {
            throw new BizException(422, "用户名附加企业编码后超长（最多 64 字符）: " + uname);
        }
        if (userQueryService.findByUsernameInTenant(targetTenantId, uname) != null) {
            throw new BizException(409, "该企业内用户名已存在: " + uname);
        }
        String role = normalizeRole(req.role(), actor);
        String mobile = normalizeMobile(req.mobile());
        String seat = req.seatNumber() == null ? "" : req.seatNumber().trim();
        validateSeatUnique(seat, null);
        String levelsJson = serializeLevels(req.pushLevels());

        SysUser u = new SysUser();
        u.setTenantId(targetTenantId);
        u.setUsername(uname);
        u.setDisplayName(req.displayName() == null || req.displayName().isBlank() ? uname : req.displayName().trim());
        u.setRole(role);
        u.setPasswordHash(passwordEncoder.encode(req.password()));
        u.setEnabled(1);
        u.setTokenVersion(1);
        u.setSeatNumber(seat);
        u.setMobile(mobile);
        u.setPushEnabled(Boolean.TRUE.equals(req.pushEnabled()) ? 1 : 0);
        u.setPushLevels(levelsJson);
        String createMenuNote = "";
        if ("SUPER_ADMIN".equalsIgnoreCase(role)) {
            u.setAllowedMenus(null);
        } else if (!actor.isSuperAdmin() && actor.allowedMenus() != null && req.allowedMenus() == null) {
            // 受限的企业管理员新建的账号不得为「未限制」，否则可制造无限制傀儡账号；继承创建者目录的交集
            List<String> inherited = MenuRegistry.sanitizeForRole(actor.allowedMenus(), role);
            u.setAllowedMenus(MenuRegistry.toJson(inherited, objectMapper));
            createMenuNote = "，继承操作目录 " + inherited;
        } else if (req.allowedMenus() != null) {
            List<String> menus = MenuRegistry.validateAndNormalize(req.allowedMenus(), role);
            u.setAllowedMenus(MenuRegistry.toJson(menus, objectMapper));
            createMenuNote = "，配置操作目录 " + menus;
        }
        u.setCreatedAt(LocalDateTime.now());
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.insert(u);

        auditLogService.record(targetTenantId, actor.username(), "USER_CREATE", "user",
                String.valueOf(u.getId()), "新增账号 " + uname + " (" + role + ")" + createMenuNote);
        return R.ok(toPublic(u, List.of(), tenant));
    }

    @PutMapping("/{id}")
    public R<Map<String, Object>> update(@PathVariable Long id, @RequestBody UpdateUserReq req, HttpServletRequest httpReq) {
        AuthUser actor = AuthContext.get(httpReq);
        if (!actor.isSuperAdmin() && (req.allowedMenus() != null || Boolean.TRUE.equals(req.resetAllowedMenus()))) {
            throw new BizException(403, "仅平台超级管理员可配置账号操作目录");
        }
        SysUser u = requireManageableUser(actor, id);

        String targetRole = req.role() != null ? normalizeRole(req.role(), actor) : u.getRole();
        boolean disabling = Boolean.FALSE.equals(req.enabled());

        if ("SUPER_ADMIN".equalsIgnoreCase(u.getRole())) {
            boolean demotingSuper = !"SUPER_ADMIN".equalsIgnoreCase(targetRole);
            if (disabling || demotingSuper) {
                long otherSuper = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getRole, "SUPER_ADMIN")
                        .eq(SysUser::getEnabled, 1)
                        .ne(SysUser::getId, id));
                if (otherSuper == 0) {
                    throw new BizException(422, "系统至少须保留一名启用状态的平台超级管理员");
                }
            }
        } else if (isTenantAdminRole(u.getRole())) {
            boolean demotingAdmin = !isAnyAdminRole(targetRole);
            if (disabling || demotingAdmin) {
                long otherTenantAdmins = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getTenantId, u.getTenantId())
                        .in(SysUser::getRole, List.of("TENANT_ADMIN", "ADMIN", "SUPER_ADMIN"))
                        .eq(SysUser::getEnabled, 1)
                        .ne(SysUser::getId, id));
                if (otherTenantAdmins == 0) {
                    throw new BizException(422, "企业至少须保留一名启用状态的管理员");
                }
            }
        }

        if (req.seatNumber() != null) {
            String seat = req.seatNumber().trim();
            validateSeatUnique(seat, id);
            u.setSeatNumber(seat);
        }
        if (req.displayName() != null && !req.displayName().isBlank()) u.setDisplayName(req.displayName().trim());
        if (req.enabled() != null) u.setEnabled(req.enabled() ? 1 : 0);
        if (req.mobile() != null) u.setMobile(normalizeMobile(req.mobile()));
        if (req.pushEnabled() != null) u.setPushEnabled(req.pushEnabled() ? 1 : 0);
        if (req.pushLevels() != null) u.setPushLevels(serializeLevels(req.pushLevels()));
        String previousRole = u.getRole();
        u.setRole(targetRole);

        // 操作目录：仅 SUPER_ADMIN 可显式配置/重置；角色变更时自动收敛越界目录
        String beforeMenus = u.getAllowedMenus();
        if ("SUPER_ADMIN".equalsIgnoreCase(targetRole) || Boolean.TRUE.equals(req.resetAllowedMenus())) {
            u.setAllowedMenus(null);
        } else if (req.allowedMenus() != null) {
            u.setAllowedMenus(MenuRegistry.toJson(
                    MenuRegistry.validateAndNormalize(req.allowedMenus(), targetRole), objectMapper));
        } else if (!Objects.equals(previousRole, targetRole)) {
            u.setAllowedMenus(MenuRegistry.toJson(
                    MenuRegistry.sanitizeForRole(
                            MenuRegistry.parseAllowedMenus(beforeMenus, objectMapper), targetRole), objectMapper));
        }
        String menuNote = "";
        if (!Objects.equals(beforeMenus, u.getAllowedMenus())) {
            menuNote = u.getAllowedMenus() == null
                    ? "，重置操作目录为默认"
                    : "，更新操作目录 " + MenuRegistry.parseAllowedMenus(u.getAllowedMenus(), objectMapper);
        }
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.updateById(u);
        if (u.getAllowedMenus() == null && beforeMenus != null) {
            // 默认字段策略不会把 NULL 写库：显式置 NULL，保证「重置操作目录」/「升级为超管」真正生效
            userMapper.update(null, new LambdaUpdateWrapper<SysUser>()
                    .eq(SysUser::getId, id)
                    .set(SysUser::getAllowedMenus, null));
        }
        userQueryService.evictUser(id);

        auditLogService.record(u.getTenantId(), actor.username(), "USER_UPDATE", "user",
                String.valueOf(id), "更新账号 " + u.getUsername() + menuNote);
        List<Map<String, Object>> bound = lineMapper.selectList(
                new LambdaQueryWrapper<SipLine>().eq(SipLine::getOwnerUserId, id))
                .stream().map(l -> Map.<String, Object>of("id", l.getId(), "name", l.getName())).toList();
        return R.ok(toPublic(u, bound, tenantService.findByIdCached(u.getTenantId())));
    }

    @PostMapping("/{id}/reset-password")
    public R<Void> resetPassword(@PathVariable Long id, @Valid @RequestBody ResetPwdReq req, HttpServletRequest httpReq) {
        AuthUser actor = AuthContext.get(httpReq);
        SysUser u = requireManageableUser(actor, id);
        u.setPasswordHash(passwordEncoder.encode(req.password()));
        // Bump tokenVersion to immediately revoke existing sessions
        u.setTokenVersion((u.getTokenVersion() == null ? 1 : u.getTokenVersion()) + 1);
        u.setUpdatedAt(LocalDateTime.now());
        userMapper.updateById(u);
        userQueryService.evictUser(id);
        auditLogService.record(u.getTenantId(), actor.username(), "USER_RESET_PWD", "user",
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
        SysUser u = requireManageableUser(current, id);
        if ("SUPER_ADMIN".equalsIgnoreCase(u.getRole())) {
            long otherEnabledSuper = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getRole, "SUPER_ADMIN")
                    .eq(SysUser::getEnabled, 1)
                    .ne(SysUser::getId, id));
            if (otherEnabledSuper == 0) {
                throw new BizException(422, "不能删除最后一名启用状态的平台超级管理员");
            }
        } else if (isTenantAdminRole(u.getRole())) {
            long otherEnabledAdmins = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                    .eq(SysUser::getTenantId, u.getTenantId())
                    .in(SysUser::getRole, List.of("TENANT_ADMIN", "ADMIN", "SUPER_ADMIN"))
                    .eq(SysUser::getEnabled, 1)
                    .ne(SysUser::getId, id));
            if (otherEnabledAdmins == 0) {
                throw new BizException(422, "不能删除企业最后一名启用状态的管理员");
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
        auditLogService.record(u.getTenantId(), current.username(), "USER_DELETE", "user",
                String.valueOf(id), "删除账号并解绑 " + unbound + " 条线路: " + u.getUsername());
        return R.ok();
    }

    private SysUser requireManageableUser(AuthUser actor, Long targetId) {
        SysUser u = userMapper.selectById(targetId);
        if (u == null) {
            throw new BizException(404, "账号不存在");
        }
        if (!actor.isSuperAdmin()) {
            if (!Objects.equals(u.getTenantId(), actor.tenantId())) {
                throw new BizException(403, "无权操作其他企业的账号");
            }
            if ("SUPER_ADMIN".equalsIgnoreCase(u.getRole())) {
                throw new BizException(403, "无权操作平台超级管理员账号");
            }
        }
        return u;
    }

    private void validateSeatUnique(String seatNumber, Long excludeUserId) {
        if (seatNumber == null || seatNumber.isBlank()) return;
        LambdaQueryWrapper<SysUser> qw = new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getSeatNumber, seatNumber);
        if (excludeUserId != null) {
            qw.ne(SysUser::getId, excludeUserId);
        }
        if (userMapper.selectCount(qw) > 0) {
            throw new BizException(409, "CTI 坐席号「" + seatNumber + "」已被其他账号占用，请更换坐席号");
        }
    }

    private String normalizeRole(String role, AuthUser actor) {
        if (role == null || role.isBlank()) return "EMPLOYEE";
        String up = role.trim().toUpperCase(Locale.ROOT);
        if ("ADMIN".equals(up)) {
            up = "TENANT_ADMIN";
        }
        if ("SUPER_ADMIN".equals(up)) {
            if (!actor.isSuperAdmin()) {
                throw new BizException(403, "仅平台超级管理员可授予 SUPER_ADMIN 角色");
            }
            return "SUPER_ADMIN";
        }
        if (!"TENANT_ADMIN".equals(up) && !"EMPLOYEE".equals(up)) {
            throw new BizException(422, "角色仅支持 SUPER_ADMIN、TENANT_ADMIN 或 EMPLOYEE");
        }
        return up;
    }

    private static boolean isTenantAdminRole(String role) {
        return "TENANT_ADMIN".equalsIgnoreCase(role) || "ADMIN".equalsIgnoreCase(role);
    }

    private static boolean isAnyAdminRole(String role) {
        return "SUPER_ADMIN".equalsIgnoreCase(role) || isTenantAdminRole(role);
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

    private Map<String, Object> toPublic(SysUser u, List<Map<String, Object>> lines, SysTenant tenant) {
        List<String> levels;
        try {
            levels = objectMapper.readValue(u.getPushLevels() == null ? "[]" : u.getPushLevels(), new TypeReference<>() {});
        } catch (Exception e) {
            levels = List.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.getId());
        m.put("tenantId", u.getTenantId());
        m.put("tenantName", tenant == null ? "" : tenant.getName());
        m.put("username", u.getUsername());
        m.put("displayName", u.getDisplayName());
        m.put("role", u.getRole());
        m.put("enabled", u.getEnabled() != null && u.getEnabled() == 1);
        m.put("seatNumber", u.getSeatNumber());
        m.put("mobile", u.getMobile());
        m.put("pushEnabled", u.getPushEnabled() != null && u.getPushEnabled() == 1);
        m.put("pushLevels", levels);
        m.put("allowedMenus", "SUPER_ADMIN".equalsIgnoreCase(u.getRole()) ? null
                : MenuRegistry.parseAllowedMenus(u.getAllowedMenus(), objectMapper));
        m.put("lines", lines);
        m.put("lastLoginAt", u.getLastLoginAt());
        m.put("createdAt", u.getCreatedAt());
        return m;
    }
}
