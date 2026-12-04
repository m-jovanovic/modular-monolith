package io.orbit.modules.users.infrastructure.authentication;

import io.orbit.common.infrastructure.Argon2idPasswordHasher;
import io.orbit.modules.users.domain.abstractions.IPasswordHasher;

public final class UsersPasswordHasherAdapter implements IPasswordHasher {
    private final Argon2idPasswordHasher argon2Hasher;

    public UsersPasswordHasherAdapter(Argon2idPasswordHasher argon2Hasher) {
        this.argon2Hasher = argon2Hasher;
    }

    @Override
    public String hash(String password) {
        return argon2Hasher.hash(password);
    }

    @Override
    public boolean verify(String password, String passwordHash) {
        return argon2Hasher.verify(password, passwordHash);
    }

    @Override
    public boolean needsRehash(String passwordHash) {
        return argon2Hasher.needsRehash(passwordHash);
    }

    @Override
    public void verifyDummy(String password) {
        argon2Hasher.verifyDummy(password);
    }
}
