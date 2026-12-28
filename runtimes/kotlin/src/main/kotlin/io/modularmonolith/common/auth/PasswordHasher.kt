package io.modularmonolith.common.auth

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import kotlin.io.encoding.Base64

/**
 * Argon2id password hashes in the PHC string format every runtime reads. One hash takes 19 MiB and more CPU than a
 * whole request, so hashes run on their own threads, at most one per core: a burst of logins waits here instead of
 * slowing the rest.
 */
class PasswordHasher : AutoCloseable {
    private val dispatcher = Executors.newFixedThreadPool(
        Runtime.getRuntime().availableProcessors(),
        Thread.ofPlatform().daemon().name("argon2id-", 0).factory(),
    ).asCoroutineDispatcher()
    private val random = SecureRandom()

    suspend fun hash(password: String): String = hash(password, ByteArray(SALT_BYTES).also(random::nextBytes))

    internal suspend fun hash(password: String, salt: ByteArray): String = withContext(dispatcher) {
        val hash = derive(password, salt, MEMORY_KIB, ITERATIONS, PARALLELISM, HASH_BYTES)
        "\$argon2id\$v=19\$m=$MEMORY_KIB,t=$ITERATIONS,p=$PARALLELISM\$${BASE64.encode(salt)}\$${BASE64.encode(hash)}"
    }

    /** False when the password is wrong or [encoded] is not an Argon2id hash with sensible parameters. */
    suspend fun verify(password: String, encoded: String): Boolean = withContext(dispatcher) {
        val expected = PhcHash.parse(encoded) ?: return@withContext false
        val actual = with(expected) { derive(password, salt, memoryKib, iterations, parallelism, hash.size) }
        MessageDigest.isEqual(expected.hash, actual)
    }

    suspend fun verifyForLogin(password: String, encoded: String?): Boolean {
        if (!encoded.isNullOrBlank()) return verify(password, encoded)
        verifyNothing(password)
        return false
    }

    /** Takes as long as [verify], so a login for an unknown email does not answer faster than a wrong password. */
    suspend fun verifyNothing(password: String) {
        verify(password, DUMMY_HASH)
    }

    override fun close() = dispatcher.close()

    private class PhcHash(
        val memoryKib: Int, val iterations: Int, val parallelism: Int, val salt: ByteArray, val hash: ByteArray,
    ) {
        companion object {
            private val FORMAT = Regex(
                "\\\$argon2id\\\$v=19\\\$m=(\\d{1,9}),t=(\\d{1,9}),p=(\\d{1,9})\\\$([A-Za-z0-9+/]+)\\\$([A-Za-z0-9+/]+)",
            )

            fun parse(encoded: String): PhcHash? {
                val (memory, iterations, parallelism, salt, hash) = FORMAT.matchEntire(encoded)?.destructured
                    ?: return null
                val parsed = try {
                    PhcHash(
                        memory.toInt(), iterations.toInt(), parallelism.toInt(), BASE64.decode(salt), BASE64.decode(hash),
                    )
                } catch (_: IllegalArgumentException) {
                    return null
                }
                return parsed.takeIf { it.isSensible() }
            }
        }

        /** Without limits a stored hash could demand any amount of memory and time. */
        private fun isSensible() = memoryKib in 8..1_048_576 && iterations in 1..100 && parallelism in 1..64 &&
            salt.size in 8..64 && hash.size in 16..64
    }

    private companion object {
        const val MEMORY_KIB = 19_456
        const val ITERATIONS = 2
        const val PARALLELISM = 1
        const val SALT_BYTES = 16
        const val HASH_BYTES = 32
        const val DUMMY_HASH =
            "\$argon2id\$v=19\$m=19456,t=2,p=1\$AAECAwQFBgcICQoLDA0ODw\$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"
        val BASE64 = Base64.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

        fun derive(
            password: String, salt: ByteArray, memoryKib: Int, iterations: Int, parallelism: Int, length: Int,
        ): ByteArray {
            if (NativeArgon2id.supports(parallelism, salt.size)) {
                return NativeArgon2id.derive(password.toByteArray(), salt, memoryKib, iterations, length)
            }
            val generator = Argon2BytesGenerator()
            generator.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(memoryKib)
                    .withIterations(iterations)
                    .withParallelism(parallelism)
                    .withSalt(salt)
                    .build(),
            )
            return ByteArray(length).also { generator.generateBytes(password.toByteArray(), it) }
        }
    }
}
