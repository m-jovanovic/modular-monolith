package io.orbit.modules.users.domain.users;

import java.util.Optional;
import java.util.UUID;

public interface IUserRepository {
    Optional<User> getById(UUID id);

    Optional<User> getByIdentityId(String identityId);

    Optional<User> getByEmail(String email);

    boolean existsByEmail(String email);

    void insert(User user);

    void update(User user);
}
