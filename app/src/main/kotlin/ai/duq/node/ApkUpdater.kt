package ai.duq.node

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ReleaseManifest(
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
    val apkUrl: String,
)

class ApkUpdater(
    private val http: OkHttpClient = defaultHttpClient(),
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
) {
    companion object {
        const val DEFAULT_MANIFEST_URL =
            "https://github.com/duq-ecosystem/duq-android/releases/download/edge/version.json"

        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        private fun defaultHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(120, TimeUnit.SECONDS)
                .build()

        private fun validateManifest(manifest: ReleaseManifest): ReleaseManifest {
            if (manifest.versionCode <= 0) {
                error("invalid release manifest: versionCode=${manifest.versionCode}")
            }
            if (manifest.versionName.isBlank()) {
                error("invalid release manifest: empty versionName")
            }
            if (!SHA256_REGEX.matches(manifest.sha256)) {
                error("invalid release manifest: malformed sha256")
            }
            if (manifest.apkUrl.isBlank()) {
                error("invalid release manifest: empty apkUrl")
            }
            return manifest
        }

        internal fun cacheBustedUrl(rawUrl: String, nowMs: Long = System.currentTimeMillis()): String {
            val sep = if ('?' in rawUrl) '&' else '?'
            return "${rawUrl}${sep}t=$nowMs"
        }
    }

    internal val connectTimeoutMillis: Int
        get() = http.connectTimeoutMillis

    internal val readTimeoutMillis: Int
        get() = http.readTimeoutMillis

    fun isUpdateAvailable(
        manifest: ReleaseManifest,
        currentVersionCode: Int,
        currentVersionName: String,
    ): Boolean =
        manifest.versionCode > currentVersionCode ||
            (manifest.versionCode == currentVersionCode && manifest.versionName != currentVersionName)

    fun fetchManifest(nowMs: Long = System.currentTimeMillis()): ReleaseManifest {
        val req = Request.Builder()
            .url(cacheBustedUrl(manifestUrl, nowMs))
            .header("Cache-Control", "no-cache")
            .header("Pragma", "no-cache")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("update check failed: HTTP ${resp.code}")
            }
            val body = resp.body.string()
            val obj = JSONObject(body)
            return validateManifest(
                ReleaseManifest(
                    versionCode = obj.optInt("versionCode", 0),
                    versionName = obj.optString("versionName", "").trim(),
                    sha256 = obj.optString("sha256", "").trim().lowercase(),
                    apkUrl = obj.optString("apkUrl", "").trim(),
                ),
            )
        }
    }

    fun downloadAndVerify(cacheDir: File, manifest: ReleaseManifest, nowMs: Long = System.currentTimeMillis()): File {
        val expectedHash = manifest.sha256.trim().lowercase()
        if (!SHA256_REGEX.matches(expectedHash) || manifest.apkUrl.isBlank()) {
            error("invalid release manifest for download")
        }
        val dir = File(cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "duq-node.apk")
        val tmp = File(dir, "duq-node.apk.tmp")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val req = Request.Builder()
                .url(cacheBustedUrl(manifest.apkUrl, nowMs))
                .header("Cache-Control", "no-cache")
                .header("Pragma", "no-cache")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    error("APK download failed: HTTP ${resp.code}")
                }
                DigestInputStream(resp.body.byteStream(), digest).use { hashedIn ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = hashedIn.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
        } catch (err: Exception) {
            tmp.delete()
            throw err
        }

        val gotHash = digest.digest().joinToString("") { "%02x".format(it) }
        if (gotHash != expectedHash) {
            tmp.delete()
            error("APK SHA-256 mismatch: got $gotHash, want $expectedHash")
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }

    fun installIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
