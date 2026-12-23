package io.modularmonolith.common.auth

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandle

/**
 * Argon2id through libsodium, which the container image installs. It is about twice as fast as the JVM implementation;
 * where the library is missing, [PasswordHasher] uses that one and the hashes are the same.
 */
internal object NativeArgon2id {
    private const val SALT_BYTES = 16 // crypto_pwhash_SALTBYTES
    private const val ALGORITHM = 2 // crypto_pwhash_ALG_ARGON2ID13
    private val LIBRARIES = listOf("libsodium.so.26", "libsodium.so.23", "libsodium.so", "libsodium.dylib")

    private val pwhash: MethodHandle? = LIBRARIES.firstNotNullOfOrNull(::load)

    /** libsodium has a fixed salt length and always uses one lane. */
    fun supports(parallelism: Int, saltLength: Int): Boolean =
        pwhash != null && parallelism == 1 && saltLength == SALT_BYTES

    fun derive(password: ByteArray, salt: ByteArray, memoryKib: Int, iterations: Int, length: Int): ByteArray {
        val function = checkNotNull(pwhash) { "libsodium is not available." }
        return Arena.ofConfined().use { arena ->
            val out = arena.allocate(length.toLong())
            val passwordCopy = arena.allocate(password.size.coerceAtLeast(1).toLong())
            MemorySegment.copy(password, 0, passwordCopy, JAVA_BYTE, 0, password.size)
            val saltCopy = arena.allocateFrom(JAVA_BYTE, *salt)
            val status = function.invokeWithArguments(
                out, length.toLong(), passwordCopy, password.size.toLong(), saltCopy, iterations.toLong(),
                memoryKib * 1024L, ALGORITHM,
            )
            check(status == 0) { "libsodium could not compute the hash: out of memory." }
            out.toArray(JAVA_BYTE)
        }
    }

    private fun load(library: String): MethodHandle? = try {
        val linker = Linker.nativeLinker()
        val sodium = SymbolLookup.libraryLookup(library, Arena.global())
        val init = linker.downcallHandle(sodium.findOrThrow("sodium_init"), FunctionDescriptor.of(JAVA_INT))
        check(init.invokeWithArguments() != -1) { "libsodium could not start." }
        linker.downcallHandle(
            sodium.findOrThrow("crypto_pwhash"),
            FunctionDescriptor.of(
                JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, ADDRESS, JAVA_LONG, JAVA_LONG, JAVA_INT,
            ),
        )
    } catch (_: RuntimeException) {
        // Not installed under this name, or native access is not allowed.
        null
    }
}
