package com.aicall.security;

import com.aicall.common.BizException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 操作目录（菜单）注册表：定义各角色可分配的目录上限，并提供校验/归一化工具。
 */
public final class MenuRegistry {

    public static final String MODULE_WORKBENCH = "workbench";
    public static final String MODULE_CRM = "crm";
    public static final String MODULE_ADMIN = "admin";

    public static final List<String> WORKBENCH_MENUS = List.of(
            "/mymain/main",
            "/call/calling",
            "/dialcenter/multtask",
            "/dialcenter/callout",
            "/masscall/calllist",
            "/dialcenter/callin",
            "/dialcenter/dayshieldmanage",
            "/dialcenter/callblackmanage",
            "/bot/botview",
            "/bot/semantemelabel",
            "/statistic/mobilestatistic",
            "/statistic/financialOverview",
            "/statistic/expensereport",
            "/set/apiandpush",
            "/communicate/logsmanage"
    );

    public static final List<String> CRM_MENUS = List.of(
            "/crm/mycustomer",
            "/crm/sea",
            "/crm/workremain",
            "/crm/dialrecord"
    );

    public static final List<String> TENANT_ADMIN_MENUS = List.of(
            "/admin/users",
            "/admin/lines",
            "/admin/blacklist",
            "/admin/voices"
    );

    private static final Map<String, List<String>> MODULE_MENUS = createModuleMenus();

    private MenuRegistry() {
    }

    private static Map<String, List<String>> createModuleMenus() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put(MODULE_WORKBENCH, WORKBENCH_MENUS);
        m.put(MODULE_CRM, CRM_MENUS);
        m.put(MODULE_ADMIN, TENANT_ADMIN_MENUS);
        // 注意：不能使用 Map.copyOf / Set.copyOf —— 其迭代顺序随机，会导致模块顺序不稳定
        return Collections.unmodifiableMap(m);
    }

    /** 角色 -> 可分配的目录上限（不可变集合，保持注册顺序）。未知角色返回空集合。 */
    public static Set<String> allowedCeilingForRole(String role) {
        if (role == null) {
            return Set.of();
        }
        switch (role.toUpperCase()) {
            case "EMPLOYEE":
                return concat(WORKBENCH_MENUS, CRM_MENUS);
            case "TENANT_ADMIN":
            case "ADMIN":
                return concat(WORKBENCH_MENUS, CRM_MENUS, TENANT_ADMIN_MENUS);
            default:
                return Set.of();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(MenuRegistry.class);

    /**
     * 解析数据库中存储的 allowed_menus JSON；null/空白返回 null（表示未限制）。
     * JSON 解析失败时 Fail-Closed 返回空列表（无任何目录），绝不返回 null 造成权限放大。
     */
    public static List<String> parseAllowedMenus(String rawJson, ObjectMapper om) {
        if (rawJson == null || rawJson.isBlank()) {
            return null;
        }
        try {
            List<String> parsed = om.readValue(rawJson, new TypeReference<List<String>>() {});
            if (parsed == null) {
                return List.of();
            }
            return List.copyOf(parsed);
        } catch (Exception e) {
            log.error("allowed_menus 解析失败，已按无任何目录（Fail-Closed）处理: raw={}", rawJson, e);
            return List.of();
        }
    }

    /** 去重保序并 trim；校验非空且不超出角色上限。 */
    public static List<String> validateAndNormalize(List<String> requested, String targetRole) {
        if (requested == null || requested.isEmpty()) {
            throw new BizException(422, "请至少保留一个可访问的操作目录");
        }
        LinkedHashSet<String> distinct = new LinkedHashSet<>();
        for (String p : requested) {
            if (p == null) {
                continue;
            }
            String t = p.trim();
            if (!t.isEmpty()) {
                distinct.add(t);
            }
        }
        if (distinct.isEmpty()) {
            throw new BizException(422, "请至少保留一个可访问的操作目录");
        }
        Set<String> ceiling = allowedCeilingForRole(targetRole);
        for (String p : distinct) {
            if (!ceiling.contains(p)) {
                throw new BizException(422, "包含超出角色权限范围的操作目录: " + p);
            }
        }
        return List.copyOf(distinct);
    }

    /**
     * 角色变更时收敛既有目录；未限制（null）保持 null。
     * 过滤后为空则抛出 422 —— 绝不返回 null，否则「降级清洗为未限制 → 再升级」可洗白提权。
     */
    public static List<String> sanitizeForRole(List<String> existing, String newRole) {
        if (existing == null) {
            return null;
        }
        Set<String> ceiling = allowedCeilingForRole(newRole);
        List<String> kept = new ArrayList<>();
        for (String p : existing) {
            if (p != null && ceiling.contains(p) && !kept.contains(p)) {
                kept.add(p);
            }
        }
        if (kept.isEmpty()) {
            throw new BizException(422, "角色变更后剩余操作目录为空，请由平台超级管理员重新配置操作目录");
        }
        return List.copyOf(kept);
    }

    /** 根据用户已分配目录推导可见模块。 */
    public static List<String> resolveModules(AuthUser u) {
        if (u == null) {
            return List.of();
        }
        if (u.isSuperAdmin()) {
            return List.of(MODULE_WORKBENCH, MODULE_CRM, MODULE_ADMIN);
        }
        List<String> menus = u.allowedMenus();
        if (menus == null) {
            return u.isAdmin()
                    ? List.of(MODULE_WORKBENCH, MODULE_CRM, MODULE_ADMIN)
                    : List.of(MODULE_WORKBENCH, MODULE_CRM);
        }
        List<String> modules = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : MODULE_MENUS.entrySet()) {
            String module = e.getKey();
            if (MODULE_ADMIN.equals(module) && !u.isAdmin()) {
                continue;
            }
            for (String m : e.getValue()) {
                if (menus.contains(m)) {
                    modules.add(module);
                    break;
                }
            }
        }
        return List.copyOf(modules);
    }

    public static String toJson(List<String> menus, ObjectMapper om) {
        if (menus == null) {
            return null;
        }
        try {
            return om.writeValueAsString(menus);
        } catch (Exception e) {
            throw new BizException(422, "操作目录序列化失败");
        }
    }

    @SafeVarargs
    private static Set<String> concat(List<String>... groups) {
        LinkedHashSet<String> s = new LinkedHashSet<>();
        for (List<String> g : groups) {
            s.addAll(g);
        }
        return Set.copyOf(s);
    }
}
