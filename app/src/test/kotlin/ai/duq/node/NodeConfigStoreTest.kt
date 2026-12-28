package ai.duq.node

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NodeConfigStoreTest {
    @Test
    fun saveLoadAndClearRoundTrip() {
        val ctx = RuntimeEnvironment.getApplication()
        val store = NodeConfigStore(
            context = ctx,
            cipherProvider = object : NodeConfigStore.CipherProvider {
                override fun encrypt(plain: ByteArray): ByteArray = plain.reversedArray()
                override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext.reversedArray()
            },
        )
        assertNull(store.load())

        val creds = NodeCredentials(
            id = "11111111-1111-4111-8111-111111111111",
            name = "pixel-9",
            title = "My Phone",
            coreAddr = "duq.example.com:9090",
            nodeKey = "a".repeat(64),
            tlsPin = "pin123",
            clientOrigin = "https://duq.example.com",
        )
        store.save(creds)
        assertEquals(creds, store.load())

        store.clear()
        assertNull(store.load())
    }

    @Test
    fun androidKeystoreCipherFailsWithoutPlaintextFallbackWhenKeystoreUnavailable() {
        val provider = AndroidKeystoreCipherProvider()
        assertThrows(IllegalStateException::class.java) {
            provider.encrypt("secret-node-key".toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun androidKeystoreCipherAes256GcmFramingAndTamperValidation() {
        val secretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val provider = AndroidKeystoreCipherProvider(keyProvider = { secretKey })
        val plain = "0123456789abcdef".repeat(4).toByteArray(Charsets.UTF_8)

        val enc1 = provider.encrypt(plain)
        val enc2 = provider.encrypt(plain)

        assertEquals(2, enc1[0].toInt())
        assertEquals(12, enc1[1].toInt())
        assertEquals(2 + 12 + plain.size + 16, enc1.size)
        assertFalse("AES-GCM must generate a fresh IV per encryption", enc1.contentEquals(enc2))
        assertArrayEquals(plain, provider.decrypt(enc1))

        // Legacy v1 ciphertext from pre-hardening installed APKs ([1, iv(12), ct+tag]) decrypts seamlessly
        val legacyV1 = ByteArray(1 + 12 + plain.size + 16).apply {
            this[0] = 1
            System.arraycopy(enc1, 2, this, 1, enc1.size - 2)
        }
        assertArrayEquals(plain, provider.decrypt(legacyV1))

        // Empty ciphertext
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(ByteArray(0))
        }
        // Legacy plaintext fallback header (version 0) MUST be rejected
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(byteArrayOf(0) + plain)
        }
        // Unknown version
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(enc1.copyOf().apply { this[0] = 3 })
        }
        // Invalid IV length on v2
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(enc1.copyOf().apply { this[1] = 8 })
        }
        // Truncated v1 and v2 ciphertexts shorter than header + IV + 128-bit tag
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(ByteArray(1 + 12 + 15).apply { this[0] = 1 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            provider.decrypt(ByteArray(2 + 12 + 15).apply {
                this[0] = 2
                this[1] = 12
            })
        }
        // Tampered GCM authentication tag
        assertThrows(GeneralSecurityException::class.java) {
            val tampered = enc1.copyOf()
            tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x01).toByte()
            provider.decrypt(tampered)
        }
    }

    @Test
    fun loadReturnsNullWhenCiphertextCorruptedOrFieldsBlank() {
        val ctx = RuntimeEnvironment.getApplication()
        val secretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = NodeConfigStore(ctx, AndroidKeystoreCipherProvider(keyProvider = { secretKey }))

        File(ctx.filesDir, "duq-node.json").writeText(
            """{"name":"pixel-9","coreAddr":"duq.example.com:9090","nodeKeyEnc":"AAAA","tlsPin":"pin"}""",
        )
        assertNull(store.load())

        store.save(
            NodeCredentials(
                id = "1",
                name = "   ",
                title = "",
                coreAddr = "duq.example.com:9090",
                nodeKey = "a".repeat(64),
                tlsPin = "pin",
                clientOrigin = "",
            ),
        )
        assertNull(store.load())
        store.clear()
    }
}
