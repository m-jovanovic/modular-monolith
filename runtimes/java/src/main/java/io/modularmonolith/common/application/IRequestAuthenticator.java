package io.modularmonolith.common.application;

public interface IRequestAuthenticator {
    enum Status {
        AUTHORIZED,
        UNAUTHORIZED
    }

    record AuthResult(Status status, IPermissionService.AuthenticatedUser user) {
        public static AuthResult unauthorized() {
            return new AuthResult(Status.UNAUTHORIZED, null);
        }

        public static AuthResult authorized(IPermissionService.AuthenticatedUser user) {
            return new AuthResult(Status.AUTHORIZED, user);
        }
    }

    AuthResult authenticate(String authorizationHeader);
}
