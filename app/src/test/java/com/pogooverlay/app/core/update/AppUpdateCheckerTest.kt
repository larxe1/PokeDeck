package com.pogooverlay.app.core.update

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class AppUpdateCheckerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun isValidDriveFileId_acceptsValidAndRejectsInvalid() {
        assertTrue(AppUpdateChecker.isValidDriveFileId("1AbC_dEf-12345"))
        assertFalse(AppUpdateChecker.isValidDriveFileId(""))
        assertFalse(AppUpdateChecker.isValidDriveFileId("   "))
        assertFalse(AppUpdateChecker.isValidDriveFileId("<DRIVE_APK_FILE_ID>"))
        assertFalse(AppUpdateChecker.isValidDriveFileId("abc/def"))
        assertFalse(AppUpdateChecker.isValidDriveFileId("abc def"))
    }

    @Test
    fun driveDirectDownloadUrl_formatsWithAndWithoutCacheBust() {
        val base = AppUpdateChecker.driveDirectDownloadUrl("id_123")
        assertEquals(
            "https://drive.usercontent.google.com/download?id=id_123&export=download&confirm=t",
            base,
        )
        val busted = AppUpdateChecker.driveDirectDownloadUrl("id_123", cacheBust = true)
        assertTrue(busted.startsWith("$base&t="))
    }

    @Test
    fun isAllowedLocalDebugUrl_restrictsToLoopbackAndEmulatorHosts() {
        assertTrue(AppUpdateChecker.isAllowedLocalDebugUrl("http://10.0.2.2:18080/version.json"))
        assertTrue(AppUpdateChecker.isAllowedLocalDebugUrl("http://127.0.0.1:8080/app.apk"))
        assertTrue(AppUpdateChecker.isAllowedLocalDebugUrl("http://127.0.0.1/version.json"))
        assertFalse(AppUpdateChecker.isAllowedLocalDebugUrl("http://10.0.2.2.evil.com/app.apk"))
        assertFalse(AppUpdateChecker.isAllowedLocalDebugUrl("http://example.com/version.json"))
        assertFalse(AppUpdateChecker.isAllowedLocalDebugUrl("https://127.0.0.1:8080/version.json"))
        assertFalse(AppUpdateChecker.isAllowedLocalDebugUrl("ftp://127.0.0.1/app.apk"))
    }

    @Test
    fun compareSemver_andIsNewerRelease() {
        assertEquals(0, AppUpdateChecker.compareSemver("0.3.0", "v0.3.0"))
        assertTrue(AppUpdateChecker.compareSemver("0.3.1", "0.3.0") > 0)
        assertTrue(AppUpdateChecker.compareSemver("0.10.0", "0.3.9") > 0)
        assertTrue(AppUpdateChecker.compareSemver("1.0.0-beta.1", "0.9.9") > 0)
        assertTrue(AppUpdateChecker.compareSemver("0.3.0", "0.3.1") < 0)

        val higherBuild = RemoteReleaseInfo("0.3.0", 5L, "", "app.apk", "https://example.com/a.apk", null, null)
        assertTrue(AppUpdateChecker.isNewerRelease(higherBuild, "0.3.0", 4L))

        val sameBuildHigherSemver = RemoteReleaseInfo("0.3.1", 4L, "", "app.apk", "https://example.com/a.apk", null, null)
        assertTrue(AppUpdateChecker.isNewerRelease(sameBuildHigherSemver, "0.3.0", 4L))

        val zeroBuildHigherSemver = RemoteReleaseInfo("0.4.0", 0L, "", "app.apk", "https://example.com/a.apk", null, null)
        assertTrue(AppUpdateChecker.isNewerRelease(zeroBuildHigherSemver, "0.3.0", 4L))

        val sameRelease = RemoteReleaseInfo("0.3.0", 4L, "", "app.apk", "https://example.com/a.apk", null, null)
        assertFalse(AppUpdateChecker.isNewerRelease(sameRelease, "0.3.0", 4L))
    }

    @Test
    fun parseVersionManifestJson_handlesAliasesFallbackAndSecurityGuards() {
        val driveJson = """
            {
              "version": "v0.4.0",
              "versionCode": 5,
              "notes": "Added self-updater",
              "apkAsset": "PokeDeck-arm64-v8a.apk",
              "apkSizeBytes": 12345,
              "sha256": "ABCDEF0123",
              "driveApkFileId": "drive_apk_99"
            }
        """.trimIndent()
        val parsedDrive = AppUpdateChecker.parseVersionManifestJson(
            body = driveJson,
            isDriveMirror = true,
            sourceId = "google_drive",
        )
        assertNotNull(parsedDrive)
        assertEquals("0.4.0", parsedDrive!!.version)
        assertEquals(5L, parsedDrive.build)
        assertEquals("Added self-updater", parsedDrive.releaseNotes)
        assertEquals("abcdef0123", parsedDrive.sha256)
        assertTrue(parsedDrive.apkDownloadUrl.contains("drive.usercontent.google.com/download?id=drive_apk_99"))
        assertEquals(
            "https://github.com/larxe1/PokeDeck/releases/download/v0.4.0/PokeDeck-arm64-v8a.apk",
            parsedDrive.fallbackDownloadUrl,
        )

        val githubJson = """
            {
              "version": "0.5.0",
              "build": 6,
              "releaseNotes": "Performance polish",
              "apkAssetName": "PokeDeck-arm64-v8a.apk"
            }
        """.trimIndent()
        val parsedGithub = AppUpdateChecker.parseVersionManifestJson(
            body = githubJson,
            driveApkFileId = "drive_mirror_id",
            isDriveMirror = false,
            sourceId = "github_cdn",
        )
        assertNotNull(parsedGithub)
        assertEquals(
            "https://github.com/larxe1/PokeDeck/releases/download/v0.5.0/PokeDeck-arm64-v8a.apk",
            parsedGithub!!.apkDownloadUrl,
        )
        assertEquals(
            "https://drive.usercontent.google.com/download?id=drive_mirror_id&export=download&confirm=t",
            parsedGithub.fallbackDownloadUrl,
        )

        assertNull(AppUpdateChecker.parseVersionManifestJson("<html><body>Portal</body></html>"))
        assertNull(AppUpdateChecker.parseVersionManifestJson("   "))
        assertNull(
            AppUpdateChecker.parseVersionManifestJson(
                """{"version":"1.0.0","build":10,"apkAssetName":"Poke Deck.apk"}""",
            ),
        )
        assertNull(
            AppUpdateChecker.parseVersionManifestJson(
                """{"version":"1.0.0","build":10,"apkAssetName":"../evil.apk"}""",
            ),
        )
    }

    @Test
    fun parseGitHubApiReleaseJson_picksValidApkAndSkipsBadAssets() {
        val apiJson = """
            {
              "tag_name": "v0.6.0",
              "body": "Release notes here",
              "assets": [
                {"name": "bad name.apk", "size": 100},
                {"name": "checksums.txt", "size": 50},
                {"name": "PokeDeck-arm64-v8a.apk", "size": 456789}
              ]
            }
        """.trimIndent()

        val parsed = AppUpdateChecker.parseGitHubApiReleaseJson(
            body = apiJson,
            driveApkFileId = "drv_fallback",
        )
        assertNotNull(parsed)
        assertEquals("0.6.0", parsed!!.version)
        assertEquals("PokeDeck-arm64-v8a.apk", parsed.apkAssetName)
        assertEquals(456789L, parsed.apkSizeBytes)
        assertEquals(
            "https://github.com/larxe1/PokeDeck/releases/download/v0.6.0/PokeDeck-arm64-v8a.apk",
            parsed.apkDownloadUrl,
        )
        assertEquals(
            "https://drive.usercontent.google.com/download?id=drv_fallback&export=download&confirm=t",
            parsed.fallbackDownloadUrl,
        )
        assertNull(AppUpdateChecker.parseGitHubApiReleaseJson("<!doctype html><html></html>"))
    }

    @Test
    fun hasZipMagic_andComputeSha256Hex() {
        val zipFile = tempFolder.newFile("sample.apk")
        val bytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        zipFile.writeBytes(bytes)
        assertTrue(AppUpdateChecker.hasZipMagic(zipFile))
        val expectedSha = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }
        assertEquals(expectedSha, AppUpdateChecker.computeSha256Hex(zipFile))

        val htmlFile = tempFolder.newFile("portal.apk")
        htmlFile.writeText("<html>Login</html>")
        assertFalse(AppUpdateChecker.hasZipMagic(htmlFile))
    }

    @Test
    fun localHttpServer_endToEndManifestCheckDownloadFallbackAndGuards() = runTest {
        val fakeApk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + "PokeDeckTestApkPayload".encodeToByteArray()
        val fakeSha = MessageDigest.getInstance("SHA-256")
            .digest(fakeApk)
            .joinToString("") { "%02x".format(Locale.ROOT, it) }

        var manifestJson = ""
        val server = LoopbackHttpServer { path ->
            when (path) {
                "/version.json" -> HttpResponse(
                    status = 200,
                    reason = "OK",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = manifestJson.encodeToByteArray(),
                )
                "/good.apk" -> HttpResponse(
                    status = 200,
                    reason = "OK",
                    headers = mapOf("Content-Type" to "application/vnd.android.package-archive"),
                    body = fakeApk,
                )
                "/fail.apk" -> HttpResponse(status = 500, reason = "Internal Server Error")
                "/redirect-external" -> HttpResponse(
                    status = 302,
                    reason = "Found",
                    headers = mapOf("Location" to "http://example.com/evil.apk"),
                )
                "/html.apk" -> HttpResponse(
                    status = 200,
                    reason = "OK",
                    headers = mapOf("Content-Type" to "text/html"),
                    body = "<html>Captive portal</html>".encodeToByteArray(),
                )
                else -> HttpResponse(status = 404, reason = "Not Found")
            }
        }
        val baseUrl = "http://127.0.0.1:${server.port}"
        manifestJson = """
            {
              "version": "0.9.0",
              "build": 99,
              "notes": "Local test release",
              "apkAssetName": "PokeDeck-arm64-v8a.apk",
              "apkDownloadUrl": "$baseUrl/good.apk",
              "apkSizeBytes": ${fakeApk.size},
              "sha256": "$fakeSha"
            }
        """.trimIndent()
        server.start()

        try {
            val strictChecker = AppUpdateChecker(allowDebugCleartext = false)
            val blocked = strictChecker.checkForUpdate("0.3.0", 4L, "$baseUrl/version.json")
            assertTrue(blocked.isFailure)
            assertTrue(blocked.exceptionOrNull() is SecurityException)

            val debugChecker = AppUpdateChecker(allowDebugCleartext = true)
            val checkResult = debugChecker.checkForUpdate("0.3.0", 4L, "$baseUrl/version.json")
            assertTrue(checkResult.isSuccess)
            val available = checkResult.getOrNull() as UpdateCheckResult.UpdateAvailable
            assertEquals("0.9.0", available.release.version)
            assertEquals(99L, available.release.build)

            val targetDir = File(tempFolder.root, "apk_updates")
            val progressEvents = mutableListOf<Pair<Long, Long>>()
            val fallbackRelease = available.release.copy(
                apkDownloadUrl = "$baseUrl/fail.apk",
                fallbackDownloadUrl = "$baseUrl/good.apk",
            )
            val downloaded = debugChecker.downloadAndVerifyApk(fallbackRelease, targetDir) { done, total ->
                progressEvents.add(done to total)
            }
            assertTrue(downloaded.isSuccess)
            val file = downloaded.getOrThrow()
            assertEquals(fakeApk.size.toLong(), file.length())
            assertEquals(fakeSha, AppUpdateChecker.computeSha256Hex(file))
            assertTrue(progressEvents.isNotEmpty())

            val badRedirectRelease = available.release.copy(
                apkDownloadUrl = "$baseUrl/redirect-external",
                fallbackDownloadUrl = null,
            )
            val redirectResult = debugChecker.downloadAndVerifyApk(badRedirectRelease, targetDir) { _, _ -> }
            assertTrue(redirectResult.isFailure)
            assertTrue(redirectResult.exceptionOrNull() is SecurityException)

            val htmlRelease = available.release.copy(
                apkDownloadUrl = "$baseUrl/html.apk",
                apkSizeBytes = null,
                sha256 = null,
                fallbackDownloadUrl = null,
            )
            val htmlResult = debugChecker.downloadAndVerifyApk(htmlRelease, targetDir) { _, _ -> }
            assertTrue(htmlResult.isFailure)

            val badSizeRelease = available.release.copy(
                apkDownloadUrl = "$baseUrl/good.apk",
                apkSizeBytes = fakeApk.size.toLong() + 10L,
                fallbackDownloadUrl = null,
            )
            val badSizeResult = debugChecker.downloadAndVerifyApk(badSizeRelease, targetDir) { _, _ -> }
            assertTrue(badSizeResult.isFailure)
        } finally {
            server.close()
        }
    }

    private data class HttpResponse(
        val status: Int,
        val reason: String,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    private class LoopbackHttpServer(
        private val handler: (path: String) -> HttpResponse,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(false)
        private var acceptThread: Thread? = null

        val port: Int
            get() = serverSocket.localPort

        fun start() {
            if (!running.compareAndSet(false, true)) return
            acceptThread = Thread {
                while (running.get()) {
                    val socket = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    try {
                        socket.use { client ->
                            client.soTimeout = 5_000
                            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
                            val requestLine = reader.readLine().orEmpty()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val rawTarget = requestLine.split(' ').getOrNull(1).orEmpty()
                            val path = rawTarget.substringBefore('?')
                            val response = handler(path)

                            val headerBuilder = StringBuilder()
                                .append("HTTP/1.1 ")
                                .append(response.status)
                                .append(' ')
                                .append(response.reason)
                                .append("\r\n")
                                .append("Content-Length: ")
                                .append(response.body.size)
                                .append("\r\n")
                                .append("Connection: close\r\n")
                            response.headers.forEach { (key, value) ->
                                headerBuilder.append(key).append(": ").append(value).append("\r\n")
                            }
                            headerBuilder.append("\r\n")

                            val out = client.getOutputStream()
                            out.write(headerBuilder.toString().toByteArray(Charsets.ISO_8859_1))
                            if (response.body.isNotEmpty()) {
                                out.write(response.body)
                            }
                            out.flush()
                        }
                    } catch (_: Exception) {
                        // Ignore per-connection read/write errors during test shutdown.
                    }
                }
            }.apply {
                isDaemon = true
                name = "AppUpdateCheckerTest-LoopbackHttp"
                start()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            acceptThread?.join(2_000)
        }
    }
}
