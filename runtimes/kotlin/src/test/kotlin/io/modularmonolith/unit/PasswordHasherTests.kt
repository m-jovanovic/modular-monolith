package io.modularmonolith.unit

import io.modularmonolith.common.auth.PasswordHasher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PasswordHasherTests {
    private val hasher = PasswordHasher()

    /** Conformance spec 4.1: every runtime must produce exactly this. */
    private val vector =
        "\$argon2id\$v=19\$m=19456,t=2,p=1\$AAECAwQFBgcICQoLDA0ODw\$hFDIdEJ2XZhoZoy4PXLzYUEuMaEMBvk96XyNVwczjpY"

    @AfterTest
    fun close() = hasher.close()

    @Test
    fun `hashes the cross-runtime vector`() = runTest {
        val salt = "000102030405060708090a0b0c0d0e0f".hexToByteArray()
        assertEquals(vector, hasher.hash("Demo!Admin123", salt))
    }

    @Test
    fun `verifies only the right password`() = runTest {
        assertTrue(hasher.verify("Demo!Admin123", vector))
        assertFalse(hasher.verify("Demo!Admin124", vector))
        assertFalse(hasher.verify("", vector))
    }

    @Test
    fun `gives each hash its own salt`() = runTest {
        val first = hasher.hash("a password")
        assertNotEquals(first, hasher.hash("a password"))
        assertTrue(hasher.verify("a password", first))
    }

    @Test
    fun `refuses hashes of another format or with absurd costs`() = runTest {
        for (encoded in listOf(
            "",
            "plain text",
            vector.replace("argon2id", "argon2i"),
            vector.replace("v=19", "v=16"),
            vector.replace("m=19456", "m=99999999"),
            vector.replace("t=2", "t=0"),
            vector.replace("AAECAwQFBgcICQoLDA0ODw", "AAE"),
        )) {
            assertFalse(hasher.verify("Demo!Admin123", encoded), encoded)
        }
    }
}
