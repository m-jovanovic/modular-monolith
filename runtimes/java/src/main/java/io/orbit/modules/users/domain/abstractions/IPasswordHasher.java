package io.orbit.modules.users.domain.abstractions;

public interface IPasswordHasher {
    String hash(String password);

    boolean verify(String password, String passwordHash);

    default boolean needsRehash(String passwordHash) {
        return false;
    }

    default void verifyDummy(String password) {
    }
}
