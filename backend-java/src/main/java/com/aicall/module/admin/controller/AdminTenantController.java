package com.aicall.module.admin.controller;

import com.aicall.common.BizException;
import com.aicall.common.R;
import com.aicall.module.admin.entity.SipLine;
import com.aicall.module.admin.entity.SysTenant;
import com.aicall.module.admin.entity.SysUser;
import com.aicall.module.admin.mapper.SipLineMapper;
import com.aicall.module.admin.mapper.SysTenantMapper;
import com.aicall.module.admin.mapper.SysUserMapper;
import com.aicall.module.admin.service.AuditLogService;
import com.aicall.module.admin.service.TenantService;
import com.aicall.module.admin.service.UserQueryService;
import com.aicall.module.bot.entity.BotGroup;
import com.aicall.module.bot.mapper.BotGroupMapper;
import com.aicall.security.AuthContext;
import com.aicall.security.RequireSuperAdmin;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

@RestController
@RequestMapping("/api/v1/admin/tenants")
@RequireSuperAdmin
public class AdminTenantController {
    private static final Pattern CODE_RE = Pattern.compile("^[A-Za-z0-9_\\-]{2,48}$");
    private static final Pattern USERNAME_RE = Pattern.compile("^[A-Za-z0-9_.\\-@]{2,64}$");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final SysTenantMapper tenantMapper;
    private final SysUserMapper userMapper;
    private final SipLineMapper lineMapper;
    private final BotGroupMapper botGroupMapper;
    private final TenantService tenantService;
    private final UserQueryService userQueryService;
    private final PasswordEncoder passwordEncoder;
    private final AuditLogService auditLogService;
    private final JdbcTemplate jdbcTemplate;

    public AdminTenantController(
            SysTenantMapper tenantMapper,
            SysUserMapper userMapper,
            SipLineMapper lineMapper,
            BotGroupMapper botGroupMapper,
            TenantService tenantService,
            UserQueryService userQueryService,
            PasswordEncoder passwordEncoder,
            AuditLogService auditLogService,
            JdbcTemplate jdbcTemplate
    ) {
        this.tenantMapper = tenantMapper;
        this.userMapper = userMapper;
        this.lineMapper = lineMapper;
        this.botGroupMapper = botGroupMapper;
        this.tenantService = tenantService;
        this.userQueryService = userQueryService;
        this.passwordEncoder = passwordEncoder;
        this.auditLogService = auditLogService;
        this.jdbcTemplate = jdbcTemplate;
    }

    public record CreateTenantReq(
            String code,
            @NotBlank String name,
            String contactName,
            String contactPhone,
            Integer maxUsers,
            Integer maxConcurrency,
            String expireAt,
            String remark,
            String adminUsername,
            String adminDisplayName,
            String adminPassword
    ) {}

    public record UpdateTenantReq(
            String name,
            String contactName,
            String contactPhone,
            String status,
            Integer maxUsers,
            Integer maxConcurrency,
            String expireAt,
            Boolean clearExpireAt,
            String remark
    ) {}

    @GetMapping
    public R<List<Map<String, Object>>> list() {
        List<SysTenant> tenants = tenantService.listAll();
        List<SysUser> allUsers = userMapper.selectList(null);
        List<SipLine> allLines = lineMapper.selectList(null);

        Map<Long, Integer> userCount = new HashMap<>();
        Map<Long, Integer> activeUserCount = new HashMap<>();
        for (SysUser u : allUsers) {
            Long tid = u.getTenantId() == null ? 1L : u.getTenantId();
            userCount.merge(tid, 1, Integer::sum);
            if (u.getEnabled() != null && u.getEnabled() == 1) {
                activeUserCount.merge(tid, 1, Integer::sum);
            }
        }
        Map<Long, Integer> lineCount = new HashMap<>();
        for (SipLine l : allLines) {
            Long tid = l.getTenantId() == null ? 1L : l.getTenantId();
            lineCount.merge(tid, 1, Integer::sum);
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (SysTenant t : tenants) {
            out.add(toView(t,
                    userCount.getOrDefault(t.getId(), 0),
                    activeUserCount.getOrDefault(t.getId(), 0),
                    lineCount.getOrDefault(t.getId(), 0)));
        }
        return R.ok(out);
    }

    @PostMapping
    @Transactional
    public R<Map<String, Object>> create(@Valid @RequestBody CreateTenantReq req, HttpServletRequest httpReq) {
        String code;
        if (req.code() == null || req.code().isBlank()) {
            code = generateUniqueCode();
        } else {
            code = req.code().trim().toLowerCase(Locale.ROOT);
            if (!CODE_RE.matcher(code).matches()) {
                throw new BizException(422, "企业编码仅允许字母、数字、下划线或短横线，长度 2-48");
            }
            if (tenantService.findByCode(code) != null) {
                throw new BizException(409, "企业编码已存在: " + code);
            }
        }
        String name = req.name().trim();
        if (name.isEmpty()) {
            throw new BizException(422, "企业名称不能为空");
        }

        boolean createAdmin = req.adminUsername() != null && !req.adminUsername().isBlank();
        String adminUsername = "";
        if (createAdmin) {
            adminUsername = req.adminUsername().trim();
            if (!USERNAME_RE.matcher(adminUsername).matches()) {
                throw new BizException(422, "管理员账号仅允许字母/数字/._-@，长度 2-64");
            }
            if (userQueryService.findByUsername(adminUsername) != null) {
                throw new BizException(409, "管理员账号已存在: " + adminUsername);
            }
            if (req.adminPassword() == null || req.adminPassword().length() < 6 || req.adminPassword().length() > 64) {
                throw new BizException(422, "初始管理员密码长度须为 6-64 位");
            }
        }

        SysTenant t = new SysTenant();
        t.setCode(code);
        t.setName(name);
        t.setContactName(req.contactName() == null ? "" : req.contactName().trim());
        t.setContactPhone(req.contactPhone() == null ? "" : req.contactPhone().trim());
        t.setStatus("active");
        t.setMaxUsers(req.maxUsers() == null ? 20 : Math.max(1, req.maxUsers()));
        t.setMaxConcurrency(req.maxConcurrency() == null ? 10 : Math.max(1, req.maxConcurrency()));
        t.setExpireAt(parseExpireAt(req.expireAt()));
        t.setRemark(req.remark() == null ? "" : req.remark().trim());
        t.setCreatedAt(LocalDateTime.now());
        t.setUpdatedAt(LocalDateTime.now());
        tenantMapper.insert(t);
        tenantService.evictTenant(t.getId());

        // Bootstrap default bot group for the new tenant
        BotGroup defaultGroup = new BotGroup();
        defaultGroup.setTenantId(t.getId());
        defaultGroup.setName("默认分组");
        defaultGroup.setSortOrder(1);
        defaultGroup.setCreatedAt(LocalDateTime.now());
        botGroupMapper.insert(defaultGroup);

        int createdUsers = 0;
        if (createAdmin) {
            SysUser admin = new SysUser();
            admin.setTenantId(t.getId());
            admin.setUsername(adminUsername);
            admin.setDisplayName(req.adminDisplayName() == null || req.adminDisplayName().isBlank()
                    ? name + "管理员" : req.adminDisplayName().trim());
            admin.setRole("TENANT_ADMIN");
            admin.setPasswordHash(passwordEncoder.encode(req.adminPassword()));
            admin.setEnabled(1);
            admin.setTokenVersion(1);
            admin.setSeatNumber("");
            admin.setMobile("");
            admin.setPushEnabled(0);
            admin.setPushLevels("[]");
            admin.setCreatedAt(LocalDateTime.now());
            admin.setUpdatedAt(LocalDateTime.now());
            userMapper.insert(admin);
            createdUsers = 1;
        }

        auditLogService.record(1L, AuthContext.get(httpReq).username(), "TENANT_CREATE", "tenant",
                String.valueOf(t.getId()), "开通企业租户 " + name + " (" + code + ")" + (createAdmin ? "，含初始管理员 " + adminUsername : ""));
        return R.ok(toView(t, createdUsers, createdUsers, 0));
    }

    @PutMapping("/{id}")
    public R<Map<String, Object>> update(@PathVariable Long id, @RequestBody UpdateTenantReq req, HttpServletRequest httpReq) {
        SysTenant t = tenantMapper.selectById(id);
        if (t == null) {
            throw new BizException(404, "企业租户不存在");
        }
        if (req.name() != null && !req.name().isBlank()) {
            t.setName(req.name().trim());
        }
        if (req.contactName() != null) {
            t.setContactName(req.contactName().trim());
        }
        if (req.contactPhone() != null) {
            t.setContactPhone(req.contactPhone().trim());
        }
        if (req.status() != null && !req.status().isBlank()) {
            String st = req.status().trim().toLowerCase(Locale.ROOT);
            if (!st.equals("active") && !st.equals("suspended")) {
                throw new BizException(422, "企业状态仅支持 active 或 suspended");
            }
            if (Long.valueOf(1L).equals(id) && !"active".equals(st)) {
                throw new BizException(422, "不能停用平台默认主租户");
            }
            t.setStatus(st);
        }
        if (req.maxUsers() != null) {
            t.setMaxUsers(Math.max(1, req.maxUsers()));
        }
        if (req.maxConcurrency() != null) {
            t.setMaxConcurrency(Math.max(1, req.maxConcurrency()));
        }
        if (Boolean.TRUE.equals(req.clearExpireAt())) {
            t.setExpireAt(null);
        } else if (req.expireAt() != null) {
            t.setExpireAt(parseExpireAt(req.expireAt()));
        }
        if (req.remark() != null) {
            t.setRemark(req.remark().trim());
        }
        t.setUpdatedAt(LocalDateTime.now());
        tenantMapper.updateById(t);
        tenantService.evictTenant(id);

        int pausedTasks = 0;
        if ("suspended".equalsIgnoreCase(t.getStatus())) {
            pausedTasks = jdbcTemplate.update(
                    "UPDATE dial_task SET status = 'paused', updated_at = ? WHERE tenant_id = ? AND status = 'running'",
                    LocalDateTime.now(), id
            );
        }

        String note = "更新企业租户 " + t.getName() + "（状态=" + t.getStatus() + "）"
                + (pausedTasks > 0 ? "，已自动暂停 " + pausedTasks + " 个运行中外呼任务" : "");
        auditLogService.record(1L, AuthContext.get(httpReq).username(), "TENANT_UPDATE", "tenant",
                String.valueOf(id), note);

        int uCnt = Math.toIntExact(userMapper.selectCount(new LambdaQueryWrapper<SysUser>().eq(SysUser::getTenantId, id)));
        int aCnt = Math.toIntExact(userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getTenantId, id).eq(SysUser::getEnabled, 1)));
        int lCnt = Math.toIntExact(lineMapper.selectCount(new LambdaQueryWrapper<SipLine>().eq(SipLine::getTenantId, id)));
        return R.ok(toView(t, uCnt, aCnt, lCnt));
    }

    private String generateUniqueCode() {
        String alphabet = "abcdefghjkmnpqrstuvwxyz23456789";
        java.security.SecureRandom rnd = new java.security.SecureRandom();
        for (int attempt = 0; attempt < 20; attempt++) {
            StringBuilder sb = new StringBuilder("ent_");
            for (int i = 0; i < 6; i++) {
                sb.append(alphabet.charAt(rnd.nextInt(alphabet.length())));
            }
            String candidate = sb.toString();
            if (tenantService.findByCode(candidate) == null) {
                return candidate;
            }
        }
        return "ent_" + Long.toString(System.currentTimeMillis(), 36);
    }

    private LocalDateTime parseExpireAt(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim().replace("T", " ");
        if (s.length() == 10) {
            s = s + " 23:59:59";
        }
        try {
            return LocalDateTime.parse(s, DT_FMT);
        } catch (Exception e) {
            throw new BizException(422, "到期时间格式无效，应为 yyyy-MM-dd 或 yyyy-MM-dd HH:mm:ss");
        }
    }

    private Map<String, Object> toView(SysTenant t, int userCount, int activeUserCount, int lineCount) {
        boolean expired = t.getExpireAt() != null && t.getExpireAt().isBefore(LocalDateTime.now());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", t.getId());
        m.put("code", t.getCode());
        m.put("name", t.getName());
        m.put("contactName", t.getContactName() == null ? "" : t.getContactName());
        m.put("contactPhone", t.getContactPhone() == null ? "" : t.getContactPhone());
        m.put("status", t.getStatus());
        m.put("active", tenantService.isTenantActive(t));
        m.put("expired", expired);
        m.put("maxUsers", t.getMaxUsers());
        m.put("maxConcurrency", t.getMaxConcurrency());
        m.put("expireAt", t.getExpireAt());
        m.put("remark", t.getRemark() == null ? "" : t.getRemark());
        m.put("userCount", userCount);
        m.put("activeUserCount", activeUserCount);
        m.put("lineCount", lineCount);
        m.put("createdAt", t.getCreatedAt());
        m.put("updatedAt", t.getUpdatedAt());
        return m;
    }
}
