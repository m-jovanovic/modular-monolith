package io.orbit.common.presentation;

import io.orbit.common.application.IPermissionService;
import jakarta.servlet.http.HttpServletRequest;

public final class OrbitAuthContext {
    public static final String ATTR_USER = "io.orbit.authenticatedUser";

    private OrbitAuthContext() {
    }

    public static IPermissionService.AuthenticatedUser currentUser(HttpServletRequest request) {
        Object attr = request.getAttribute(ATTR_USER);
        if (attr instanceof IPermissionService.AuthenticatedUser user) {
            return user;
        }
        return null;
    }
}
