package ai.duq.node

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApkUpdaterTest {
    @Test
    fun defaultHttpClientConfiguresExplicitTimeouts() {
        val updater = ApkUpdater()
        assertTrue(updater.connectTimeoutMillis > 0)
        assertTrue(updater.readTimeoutMillis >= updater.connectTimeoutMillis)
    }

    @Test
    fun fetchManifestAndDownloadVerifiesSha256InSinglePass() {
        val payload = "fake-signed-apk-payload".toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

        MockWebServer().use { server ->
            server.start()
            val apkUrl = server.url("/duq-node.apk").toString()
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """{"versionCode":7,"versionName":"abc12345","sha256":"$digest","apkUrl":"$apkUrl"}""",
                ),
            )
            server.enqueue(MockResponse(code = 200, body = String(payload)))

            val updater = ApkUpdater(manifestUrl = server.url("/version.json").toString())
            val manifest = updater.fetchManifest(nowMs = 1700000000123L)
            assertEquals(7, manifest.versionCode)
            assertEquals("abc12345", manifest.versionName)
            assertTrue(updater.isUpdateAvailable(manifest, currentVersionCode = 6, currentVersionName = "old"))
            assertTrue(updater.isUpdateAvailable(manifest, currentVersionCode = 7, currentVersionName = "different-sha"))
            assertFalse(updater.isUpdateAvailable(manifest, currentVersionCode = 7, currentVersionName = "abc12345"))
            assertFalse(updater.isUpdateAvailable(manifest, currentVersionCode = 8, currentVersionName = "newer"))

            val ctx = RuntimeEnvironment.getApplication()
            val out = updater.downloadAndVerify(ctx.cacheDir, manifest, nowMs = 1700000000456L)
            assertTrue(out.isFile)
            assertEquals("fake-signed-apk-payload", out.readText())
            assertFalse(File(out.parentFile, "duq-node.apk.tmp").exists())

            val req1 = server.takeRequest()
            assertEquals("/version.json?t=1700000000123", req1.url.encodedPath + "?" + req1.url.encodedQuery)
            assertEquals("no-cache", req1.headers["Cache-Control"])
            val req2 = server.takeRequest()
            assertEquals("/duq-node.apk?t=1700000000456", req2.url.encodedPath + "?" + req2.url.encodedQuery)
            assertEquals("no-cache", req2.headers["Cache-Control"])
        }
    }

    @Test
    fun fetchManifestRejectsInvalidFields() {
        MockWebServer().use { server ->
            server.start()
            val apkUrl = server.url("/duq-node.apk").toString()
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """{"versionCode":0,"versionName":"abc","sha256":"${"a".repeat(64)}","apkUrl":"$apkUrl"}""",
                ),
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """{"versionCode":5,"versionName":"","sha256":"${"a".repeat(64)}","apkUrl":"$apkUrl"}""",
                ),
            )
            server.enqueue(
                MockResponse(
                    code = 200,
                    body = """{"versionCode":5,"versionName":"abc","sha256":"not-hex","apkUrl":"$apkUrl"}""",
                ),
            )

            val updater = ApkUpdater(manifestUrl = server.url("/version.json").toString())
            repeat(3) {
                assertThrows(IllegalStateException::class.java) {
                    updater.fetchManifest()
                }
            }
        }
    }

    @Test(expected = IllegalStateException::class)
    fun downloadRejectsSha256Mismatch() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse(code = 200, body = "tampered-apk"))

            val updater = ApkUpdater(manifestUrl = server.url("/version.json").toString())
            val manifest = ReleaseManifest(
                versionCode = 8,
                versionName = "def67890",
                sha256 = "0".repeat(64),
                apkUrl = server.url("/duq-node.apk").toString(),
            )
            val cache = File(RuntimeEnvironment.getApplication().cacheDir, "mismatch-test")
            updater.downloadAndVerify(cache, manifest)
        }
    }
}
