package com.aicall.security;

import jakarta.servlet.http.HttpServletRequest;

public final class AuthContext {
    public static final String ATTR_USER = "AICALL_AUTH_USER";

    private AuthContext() {}

    public static AuthUser get(HttpServletRequest req) {
        return (AuthUser) req.getAttribute(ATTR_USER);
    }

    public static void set(HttpServletRequest req, AuthUser user) {
        req.setAttribute(ATTR_USER, user);
    }
}
