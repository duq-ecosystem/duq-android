package ai.duq.node

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class ReleaseManifest(
    val versionCode: Int,
    val versionName: String,
    val sha256: String,
    val apkUrl: String,
)

class ApkUpdater(
    private val http: OkHttpClient = OkHttpClient(),
    private val manifestUrl: String = DEFAULT_MANIFEST_URL,
) {
    companion object {
        const val DEFAULT_MANIFEST_URL =
            "https://github.com/duq-ecosystem/duq-android/releases/download/edge/version.json"

        fun sha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    fun fetchManifest(): ReleaseManifest {
        val req = Request.Builder().url(manifestUrl).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("update check failed: HTTP ${resp.code}")
            }
            val body = resp.body.string()
            val obj = JSONObject(body)
            return ReleaseManifest(
                versionCode = obj.getInt("versionCode"),
                versionName = obj.getString("versionName"),
                sha256 = obj.getString("sha256").lowercase(),
                apkUrl = obj.getString("apkUrl"),
            )
        }
    }

    fun downloadAndVerify(cacheDir: File, manifest: ReleaseManifest): File {
        val dir = File(cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "duq-node.apk")
        val tmp = File(dir, "duq-node.apk.tmp")
        val req = Request.Builder().url(manifest.apkUrl).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                error("APK download failed: HTTP ${resp.code}")
            }
            tmp.outputStream().use { out ->
                resp.body.byteStream().copyTo(out)
            }
        }
        val gotHash = sha256Hex(tmp)
        if (!gotHash.equals(manifest.sha256, ignoreCase = true)) {
            tmp.delete()
            error("APK SHA-256 mismatch: got $gotHash, want ${manifest.sha256}")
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
