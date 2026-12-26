package ai.duq.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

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
}
