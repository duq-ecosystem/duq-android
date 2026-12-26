package ai.duq.node

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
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
        val obj = JSONObject()
            .put("id", creds.id)
            .put("name", creds.name)
            .put("title", creds.title)
            .put("coreAddr", creds.coreAddr)
            .put("nodeKeyEnc", Base64.encodeToString(cipherProvider.encrypt(creds.nodeKey.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP))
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

class AndroidKeystoreCipherProvider : NodeConfigStore.CipherProvider {
    companion object {
        private const val KEY_ALIAS = "duq_node_key_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val TAG_BITS = 128
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val key = getOrCreateKey() ?: return xorFallback(plain)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain)
        return ByteArray(1 + iv.size + sealed.size).apply {
            this[0] = 1
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(sealed, 0, this, 1 + iv.size, sealed.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        if (ciphertext.isEmpty()) return ByteArray(0)
        if (ciphertext[0].toInt() == 0) {
            return ciphertext.copyOfRange(1, ciphertext.size)
        }
        val key = getOrCreateKey() ?: throw IllegalStateException("AndroidKeyStore key unavailable")
        val iv = ciphertext.copyOfRange(1, 1 + IV_LEN)
        val sealed = ciphertext.copyOfRange(1 + IV_LEN, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(sealed)
    }

    private fun getOrCreateKey(): SecretKey? =
        runCatching {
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
        }.getOrNull()

    private fun xorFallback(plain: ByteArray): ByteArray {
        val out = ByteArray(1 + plain.size)
        out[0] = 0
        System.arraycopy(plain, 0, out, 1, plain.size)
        return out
    }
}
