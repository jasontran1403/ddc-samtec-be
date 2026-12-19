package com.ddc.reconcile.auth;

import com.ddc.reconcile.common.enums.Role;

/** Principal gon dat trong SecurityContext sau khi xac thuc JWT. */
public record UserPrincipal(Long id, String username, Role role) {}
