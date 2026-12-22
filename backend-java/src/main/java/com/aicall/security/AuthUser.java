package com.aicall.security;

public record AuthUser(
        Long id,
        Long tenantId,
        String username,
        String displayName,
        String role,
        String seatNumber
) {
    public boolean isSuperAdmin() {
        return "SUPER_ADMIN".equalsIgnoreCase(role);
    }

    public boolean isTenantAdmin() {
        return "TENANT_ADMIN".equalsIgnoreCase(role) || "ADMIN".equalsIgnoreCase(role);
    }

    public boolean isAdmin() {
        return isSuperAdmin() || isTenantAdmin();
    }
}
