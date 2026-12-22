package com.ddc.reconcile.auth;

import com.ddc.reconcile.common.ApiException;
import com.ddc.reconcile.common.enums.Role;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Lay user hien tai tu SecurityContext (chi dung tren LUONG REQUEST). */
public final class AuthUtil {
    private AuthUtil() {}

    public static UserPrincipal currentOrNull() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a != null && a.getPrincipal() instanceof UserPrincipal p) return p;
        return null;
    }

    public static UserPrincipal current() {
        UserPrincipal p = currentOrNull();
        if (p == null) throw ApiException.unauthorized("Chưa đăng nhập");
        return p;
    }

    public static Long currentUserId() {
        return current().id();
    }

    public static boolean isAdmin() {
        UserPrincipal p = currentOrNull();
        return p != null && p.role() == Role.ADMIN;
    }
}
