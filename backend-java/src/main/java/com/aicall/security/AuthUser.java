package com.aicall.security;

public record AuthUser(
        Long id,
        Long tenantId,
        String username,
        String displayName,
        String role,
        String seatNumber
) {
    public boolean isAdmin() {
        return "ADMIN".equalsIgnoreCase(role);
    }
}
