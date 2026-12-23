package io.modularmonolith.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.modularmonolith.common.auth.Argon2idPasswordHasher;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.junit.jupiter.api.Test;

class Argon2idHasherTests {

    // Whichever implementation computes the hash (libsodium when installed, BouncyCastle otherwise), it must be the
    // standard Argon2id, so hashes stored by any runtime verify in every other one.
    @Test
    void hashMatchesTheReferenceImplementation() {
        byte[] salt = new byte[16];
        for (int i = 0; i < salt.length; i++) {
            salt[i] = (byte) i;
        }
        try (Argon2idPasswordHasher hasher = new Argon2idPasswordHasher()) {
            String encoded = hasher.hashWithSalt("Pässword!123", salt);

            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(19_456)
                    .withIterations(2)
                    .withParallelism(1)
                    .withSalt(salt)
                    .build());
            byte[] expected = new byte[32];
            generator.generateBytes("Pässword!123".getBytes(StandardCharsets.UTF_8), expected);

            String encoder = Base64.getEncoder().withoutPadding().encodeToString(expected);
            assertEquals("$argon2id$v=19$m=19456,t=2,p=1$AAECAwQFBgcICQoLDA0ODw$" + encoder, encoded);
            assertTrue(hasher.verify("Pässword!123", encoded));
            assertFalse(hasher.verify("Pässword!124", encoded));
            assertTrue(hasher.verify("", hasher.hash("")));
        }
    }

    // Hashes written with other parameters (more lanes, a longer salt) are not computed by libsodium.
    @Test
    void verifiesAHashMadeWithOtherParameters() {
        byte[] salt = "a salt of 20 bytes!!".getBytes(StandardCharsets.UTF_8);
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(64).withIterations(3).withParallelism(4).withSalt(salt).build());
        byte[] hash = new byte[24];
        generator.generateBytes("Pässword!123".getBytes(StandardCharsets.UTF_8), hash);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        String tail = encoder.encodeToString(salt) + "$" + encoder.encodeToString(hash);

        try (Argon2idPasswordHasher hasher = new Argon2idPasswordHasher()) {
            assertTrue(hasher.verify("Pässword!123", "$argon2id$v=19$m=64,t=3,p=4$" + tail));
            assertFalse(hasher.verify("Pässword!124", "$argon2id$v=19$m=64,t=3,p=4$" + tail));
            for (String refused : new String[] {
                    "$argon2id$v=16$m=64,t=3,p=4$" + tail, "$argon2id$v=19$m=64,t=3,x=4$" + tail,
                    "$argon2id$v=19$m=64,t=0,p=4$" + tail, "$argon2id$v=19$m=many,t=3,p=4$" + tail,
                    "$argon2id$v=19$m=64,t=3,p=4$c2FsdA$aGFzaA"}) {
                assertFalse(hasher.verify("Pässword!123", refused), refused);
            }
        }
    }
}
