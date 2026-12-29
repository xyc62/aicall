package com.aicall.security;

import java.util.List;

public record AuthUser(
        Long id,
        Long tenantId,
        String username,
        String displayName,
        String role,
        String seatNumber,
        List<String> allowedMenus
) {
    /** allowedMenus 为 null 表示未做目录限制（可见角色上限内的全部目录）。 */
    public AuthUser(Long id, Long tenantId, String username, String displayName, String role, String seatNumber) {
        this(id, tenantId, username, displayName, role, seatNumber, null);
    }

    public boolean isSuperAdmin() {
        return "SUPER_ADMIN".equalsIgnoreCase(role);
    }

    public boolean isTenantAdmin() {
        return "TENANT_ADMIN".equalsIgnoreCase(role) || "ADMIN".equalsIgnoreCase(role);
    }

    public boolean isAdmin() {
        return isSuperAdmin() || isTenantAdmin();
    }

    public boolean hasMenuAccess(String menuPath) {
        if (isSuperAdmin() || allowedMenus == null) {
            return true;
        }
        return allowedMenus.contains(menuPath);
    }

    public boolean hasAnyMenuAccess(String... menuPaths) {
        if (isSuperAdmin() || allowedMenus == null) {
            return true;
        }
        if (menuPaths == null) {
            return false;
        }
        for (String p : menuPaths) {
            if (allowedMenus.contains(p)) {
                return true;
            }
        }
        return false;
    }
}
