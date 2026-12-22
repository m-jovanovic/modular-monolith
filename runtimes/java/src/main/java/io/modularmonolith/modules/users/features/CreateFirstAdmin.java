package io.modularmonolith.modules.users.features;

import io.modularmonolith.common.auth.Argon2idPasswordHasher;
import io.modularmonolith.common.domain.Result;
import io.modularmonolith.modules.users.database.UsersDb;
import io.modularmonolith.modules.users.domain.users.Role;
import io.modularmonolith.modules.users.domain.users.User;
import io.modularmonolith.modules.users.domain.users.UserErrors;
import io.modularmonolith.modules.users.features.RegisterUser.RegisterUserCommand;
import io.modularmonolith.modules.users.features.RegisterUser.RegisterUserCommandHandler;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** The CreateFirstAdmin use case: its request type and handler. The host calls it at startup; it has no endpoint. */
public final class CreateFirstAdmin {
    private CreateFirstAdmin() {
    }

    /** The operator's configuration. */
    public static record CreateFirstAdminCommand(String email, String password) {
    }

    /**
     * Gives a new installation its first administrator. It does nothing once any active user has the Admin role,
     * so the configuration can stay in place.
     */
    public static final class CreateFirstAdminCommandHandler {
        private final RegisterUserCommandHandler registerHandler;
        private final Argon2idPasswordHasher hasher;
        private final UsersDb uow;

        public CreateFirstAdminCommandHandler(
                RegisterUserCommandHandler registerHandler, Argon2idPasswordHasher hasher, UsersDb uow) {
            this.registerHandler = registerHandler;
            this.hasher = hasher;
            this.uow = uow;
        }

        /** Returns true when it created or promoted the administrator, and false when there already is one. */
        public Result<Boolean> handle(CreateFirstAdminCommand cmd) {
            if (uow.adminExists()) {
                return Result.success(false);
            }

            Result<UUID> registered = registerHandler.handle(
                    new RegisterUserCommand(cmd.email(), cmd.password(), "First", "Administrator"), Role.ADMIN);
            if (registered.isSuccess()) {
                return Result.success(true);
            }
            if (!UserErrors.EMAIL_ALREADY_IN_USE.equals(registered.error())) {
                return Result.failure(registered.error());
            }

            // Registration is open and emails are not verified, so the email alone proves nothing. Only an account
            // that also has the configured password belongs to the operator.
            Optional<User> owner = uow.getByEmail(cmd.email().trim().toLowerCase(Locale.ROOT))
                    .filter(user -> user.isActive() && hasher.verify(cmd.password(), user.passwordHash()));
            if (owner.isEmpty()) {
                return Result.failure(UserErrors.FIRST_ADMIN_EMAIL_TAKEN);
            }
            promoteToAdmin(uow, owner.get().id());
            return Result.success(true);
        }
    }

    /** Replaces an active user's roles with Admin. The row stays locked until commit. */
    static void promoteToAdmin(UsersDb uow, UUID userId) {
        uow.inTransaction(() -> {
            Optional<User> active = uow.getById(userId).filter(User::isActive);
            active.ifPresent(user -> {
                user.setSingleRole(Role.ADMIN);
                uow.update(user);
            });
            return active;
        });
    }
}
