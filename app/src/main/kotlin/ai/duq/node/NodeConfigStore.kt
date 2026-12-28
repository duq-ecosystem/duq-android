package ai.duq.node

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class NodeCredentials(
    val id: String,
    val name: String,
    val title: String,
    val coreAddr: String,
    val nodeKey: String,
    val tlsPin: String,
    val clientOrigin: String,
)

class NodeConfigStore(
    private val context: Context,
    private val cipherProvider: CipherProvider = AndroidKeystoreCipherProvider(),
) {
    interface CipherProvider {
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(ciphertext: ByteArray): ByteArray
    }

    private val configFile: File
        get() = File(context.filesDir, "duq-node.json")

    fun save(creds: NodeCredentials) {
        val sealedKey = cipherProvider.encrypt(creds.nodeKey.toByteArray(Charsets.UTF_8))
        val obj = JSONObject()
            .put("id", creds.id)
            .put("name", creds.name)
            .put("title", creds.title)
            .put("coreAddr", creds.coreAddr)
            .put("nodeKeyEnc", Base64.encodeToString(sealedKey, Base64.NO_WRAP))
            .put("tlsPin", creds.tlsPin)
            .put("clientOrigin", creds.clientOrigin)
        val tmp = File(context.filesDir, "duq-node.json.tmp")
        tmp.writeText(obj.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(configFile)) {
            configFile.writeText(obj.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    fun load(): NodeCredentials? {
        if (!configFile.isFile) return null
        return runCatching {
            val obj = JSONObject(configFile.readText(Charsets.UTF_8))
            val enc = Base64.decode(obj.getString("nodeKeyEnc"), Base64.DEFAULT)
            val nodeKey = String(cipherProvider.decrypt(enc), Charsets.UTF_8)
            val name = obj.getString("name")
            val coreAddr = obj.getString("coreAddr")
            val tlsPin = obj.getString("tlsPin")
            if (name.isBlank() || coreAddr.isBlank() || nodeKey.isBlank() || tlsPin.isBlank()) {
                return null
            }
            NodeCredentials(
                id = obj.optString("id"),
                name = name,
                title = obj.optString("title"),
                coreAddr = coreAddr,
                nodeKey = nodeKey,
                tlsPin = tlsPin,
                clientOrigin = obj.optString("clientOrigin"),
            )
        }.getOrNull()
    }

    fun clear() {
        configFile.delete()
    }
}

class AndroidKeystoreCipherProvider(
    private val keyProvider: () -> SecretKey = ::loadOrCreateAndroidKeyStoreKey,
) : NodeConfigStore.CipherProvider {
    companion object {
        private const val KEY_ALIAS = "duq_node_key_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val LEGACY_FORMAT_VERSION_V1: Byte = 1
        private const val LEGACY_V1_HEADER_BYTES = 1
        private const val LEGACY_V1_IV_LEN = 12
        private const val FORMAT_VERSION_V2: Byte = 2
        private const val V2_HEADER_BYTES = 2
        private const val MIN_IV_LEN = 12
        private const val MAX_IV_LEN = 16
        private const val TAG_BITS = 128
        private const val TAG_BYTES = TAG_BITS / 8

        private fun loadOrCreateAndroidKeyStoreKey(): SecretKey =
            try {
                val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                (ks.getKey(KEY_ALIAS, null) as? SecretKey) ?: run {
                    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                    gen.init(
                        KeyGenParameterSpec.Builder(
                            KEY_ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build(),
                    )
                    gen.generateKey()
                }
            } catch (err: Exception) {
                throw IllegalStateException("AndroidKeyStore key unavailable", err)
            }
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val key = keyProvider()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("AES-GCM cipher missing IV")
        check(iv.size in MIN_IV_LEN..MAX_IV_LEN) { "unexpected AES-GCM IV length: ${iv.size}" }
        val sealed = cipher.doFinal(plain)
        return ByteArray(V2_HEADER_BYTES + iv.size + sealed.size).apply {
            this[0] = FORMAT_VERSION_V2
            this[1] = iv.size.toByte()
            System.arraycopy(iv, 0, this, V2_HEADER_BYTES, iv.size)
            System.arraycopy(sealed, 0, this, V2_HEADER_BYTES + iv.size, sealed.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.isNotEmpty()) { "ciphertext is empty" }
        val version = ciphertext[0].toInt() and 0xFF
        val key = keyProvider()
        return when (version) {
            LEGACY_FORMAT_VERSION_V1.toInt() -> {
                require(ciphertext.size >= LEGACY_V1_HEADER_BYTES + LEGACY_V1_IV_LEN + TAG_BYTES) {
                    "v1 ciphertext truncated (${ciphertext.size} bytes)"
                }
                val secondByte = ciphertext[1].toInt() and 0xFF
                if (secondByte in MIN_IV_LEN..MAX_IV_LEN && ciphertext.size >= V2_HEADER_BYTES + secondByte + TAG_BYTES) {
                    try {
                        return decryptSlice(key, ciphertext, V2_HEADER_BYTES, secondByte)
                    } catch (_: Exception) {
                        // Fall through to 1-byte header legacy v1 layout.
                    }
                }
                decryptSlice(key, ciphertext, LEGACY_V1_HEADER_BYTES, LEGACY_V1_IV_LEN)
            }
            FORMAT_VERSION_V2.toInt() -> {
                require(ciphertext.size >= V2_HEADER_BYTES + MIN_IV_LEN + TAG_BYTES) {
                    "v2 ciphertext truncated (${ciphertext.size} bytes)"
                }
                val ivLen = ciphertext[1].toInt() and 0xFF
                require(ivLen in MIN_IV_LEN..MAX_IV_LEN && ciphertext.size >= V2_HEADER_BYTES + ivLen + TAG_BYTES) {
                    "invalid ciphertext IV length: $ivLen"
                }
                decryptSlice(key, ciphertext, V2_HEADER_BYTES, ivLen)
            }
            else -> throw IllegalArgumentException("unsupported ciphertext version: $version")
        }
    }

    private fun decryptSlice(key: SecretKey, ciphertext: ByteArray, headerBytes: Int, ivLen: Int): ByteArray {
        val iv = ciphertext.copyOfRange(headerBytes, headerBytes + ivLen)
        val sealed = ciphertext.copyOfRange(headerBytes + ivLen, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(sealed)
    }
}
