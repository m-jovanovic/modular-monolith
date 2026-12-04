package io.orbit.modules.users.domain;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

public interface IUsersDomainPorts {
    interface IUserRepository {
        Optional<User> getById(UUID id);

        Optional<User> getByIdentityId(String identityId);

        Optional<User> getByEmail(String email);

        boolean existsByEmail(String email);

        void insert(User user);

        void update(User user);
    }

    interface IPasswordHasher {
        String hash(String password);

        boolean verify(String password, String passwordHash);

        default boolean needsRehash(String passwordHash) {
            return false;
        }

        default void verifyDummy(String password) {
        }
    }

    interface IJwtProvider {
        String createToken(UUID userId, String identityId, String email, Collection<String> roles);
    }

    interface IUsersUnitOfWork {
        <T> T inTransaction(Supplier<T> action);
    }
}
