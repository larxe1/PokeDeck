package com.pogooverlay.app.core.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.coroutines.coroutineContext

class AppUpdateChecker(
    private val owner: String = DEFAULT_GITHUB_OWNER,
    private val repo: String = DEFAULT_GITHUB_REPO,
    private val defaultAssetName: String = DEFAULT_APK_ASSET_NAME,
    private val allowDebugCleartext: Boolean = false,
    private val driveVersionJsonFileId: String = DEFAULT_DRIVE_VERSION_JSON_FILE_ID,
    private val driveApkFileId: String = DEFAULT_DRIVE_APK_FILE_ID,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) {
    suspend fun checkForUpdate(
        currentVersion: String,
        currentBuild: Long,
        versionJsonUrlOverride: String? = null,
    ): Result<UpdateCheckResult> = withContext(Dispatchers.IO) {
        try {
            val outcome = if (!versionJsonUrlOverride.isNullOrBlank()) {
                if (!isAllowedUrl(versionJsonUrlOverride, allowDebugCleartext)) {
                    return@withContext Result.failure(
                        SecurityException("Refused insecure update manifest URL."),
                    )
                }
                when (
                    val overrideOutcome = fetchVersionJson(
                        url = versionJsonUrlOverride,
                        allowCleartextDownloadUrl = allowDebugCleartext,
                        isDriveMirror = false,
                        sourceLabel = "version.json",
                        sourceId = "override",
                    )
                ) {
                    FetchOutcome.NotFound -> FetchOutcome.HttpError(404, "update manifest")
                    else -> overrideOutcome
                }
            } else {
                checkDriveWithGithubFallback()
            }

            when (outcome) {
                is FetchOutcome.Found -> {
                    val isNewer = isNewerRelease(outcome.release, currentVersion, currentBuild)
                    Result.success(
                        if (isNewer) {
                            UpdateCheckResult.UpdateAvailable(outcome.release)
                        } else {
                            UpdateCheckResult.UpToDate
                        },
                    )
                }

                FetchOutcome.NotFound -> Result.success(UpdateCheckResult.NoPublishedRelease)
                is FetchOutcome.HttpError -> Result.failure(httpErrorException(outcome.code, outcome.source))
                is FetchOutcome.InvalidPayload -> Result.failure(
                    IllegalStateException("Invalid release metadata from ${outcome.source}."),
                )

                is FetchOutcome.NetworkError -> Result.failure(outcome.cause)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun checkDriveWithGithubFallback(): FetchOutcome {
        val driveOutcome = if (isValidDriveFileId(driveVersionJsonFileId)) {
            fetchVersionJson(
                url = driveDirectDownloadUrl(driveVersionJsonFileId, cacheBust = true),
                allowCleartextDownloadUrl = false,
                isDriveMirror = true,
                sourceLabel = "Google Drive version.json",
                sourceId = "google_drive",
            )
        } else {
            null
        }

        if (driveOutcome is FetchOutcome.Found) {
            val release = driveOutcome.release
            val githubFallbackUrl = release.fallbackDownloadUrl
                ?: "https://github.com/$owner/$repo/releases/download/v${release.version}/${release.apkAssetName}"
            return FetchOutcome.Found(release.copy(fallbackDownloadUrl = githubFallbackUrl))
        }

        val cdnUrl =
            "https://github.com/$owner/$repo/releases/latest/download/version.json?t=" +
                System.currentTimeMillis()
        val cdnOutcome = fetchVersionJson(
            url = cdnUrl,
            allowCleartextDownloadUrl = false,
            isDriveMirror = false,
            sourceLabel = "GitHub version.json",
            sourceId = "github_cdn",
        )
        val githubOutcome = if (cdnOutcome == FetchOutcome.NotFound) {
            fetchLatestReleaseApi()
        } else {
            cdnOutcome
        }

        if (githubOutcome is FetchOutcome.Found) {
            val driveFallbackUrl = githubOutcome.release.fallbackDownloadUrl
                ?: driveApkFileId.takeIf { isValidDriveFileId(it) }?.let { driveDirectDownloadUrl(it) }
            return FetchOutcome.Found(githubOutcome.release.copy(fallbackDownloadUrl = driveFallbackUrl))
        }

        return if (
            githubOutcome == FetchOutcome.NotFound &&
            driveOutcome != null &&
            driveOutcome != FetchOutcome.NotFound
        ) {
            driveOutcome
        } else {
            githubOutcome
        }
    }

    private fun fetchVersionJson(
        url: String,
        allowCleartextDownloadUrl: Boolean,
        isDriveMirror: Boolean,
        sourceLabel: String,
        sourceId: String,
    ): FetchOutcome {
        return try {
            val result = openConnectionWithRedirects(
                initialUrl = url,
                headers = mapOf(
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "User-Agent" to USER_AGENT,
                ),
                allowCleartext = allowCleartextDownloadUrl,
            )
            try {
                when {
                    result.responseCode == HttpURLConnection.HTTP_NOT_FOUND -> FetchOutcome.NotFound
                    result.responseCode !in 200..299 -> FetchOutcome.HttpError(result.responseCode, sourceLabel)
                    else -> {
                        val body = readUtf8BodyBounded(result.connection)
                        val parsed = parseVersionManifestJson(
                            body = body,
                            owner = owner,
                            repo = repo,
                            defaultAssetName = defaultAssetName,
                            driveApkFileId = driveApkFileId,
                            allowCleartextDownloadUrl = allowCleartextDownloadUrl,
                            isDriveMirror = isDriveMirror,
                            sourceId = sourceId,
                        )
                        if (parsed != null) {
                            FetchOutcome.Found(parsed)
                        } else {
                            FetchOutcome.InvalidPayload(sourceLabel)
                        }
                    }
                }
            } finally {
                result.connection.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            FetchOutcome.NetworkError(e)
        } catch (e: IOException) {
            FetchOutcome.NetworkError(e)
        }
    }

    private fun fetchLatestReleaseApi(): FetchOutcome {
        val url = "https://api.github.com/repos/$owner/$repo/releases/latest"
        return try {
            val result = openConnectionWithRedirects(
                initialUrl = url,
                headers = mapOf(
                    "Accept" to "application/vnd.github+json",
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "User-Agent" to USER_AGENT,
                ),
                allowCleartext = false,
            )
            try {
                when {
                    result.responseCode == HttpURLConnection.HTTP_NOT_FOUND -> FetchOutcome.NotFound
                    result.responseCode !in 200..299 -> FetchOutcome.HttpError(result.responseCode, "GitHub API")
                    else -> {
                        val body = readUtf8BodyBounded(result.connection)
                        val parsed = parseGitHubApiReleaseJson(
                            body = body,
                            owner = owner,
                            repo = repo,
                            driveApkFileId = driveApkFileId,
                        )
                        if (parsed != null) {
                            FetchOutcome.Found(parsed)
                        } else {
                            FetchOutcome.InvalidPayload("GitHub API")
                        }
                    }
                }
            } finally {
                result.connection.disconnect()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            FetchOutcome.NetworkError(e)
        } catch (e: IOException) {
            FetchOutcome.NetworkError(e)
        }
    }

    suspend fun downloadAndVerifyApk(
        release: RemoteReleaseInfo,
        targetDir: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val candidateUrls = buildList {
            add(release.apkDownloadUrl)
            val fallback = release.fallbackDownloadUrl?.trim()?.takeIf { it.isNotEmpty() }
            if (fallback != null && fallback != release.apkDownloadUrl) {
                add(fallback)
            }
        }

        targetDir.mkdirs()
        var lastError: Throwable = IllegalStateException("No download URL available.")

        for (candidateUrl in candidateUrls) {
            val attempt = downloadAndVerifyFromUrl(
                downloadUrl = candidateUrl,
                release = release,
                targetDir = targetDir,
                onProgress = onProgress,
            )
            if (attempt.isSuccess) return@withContext attempt
            val error = attempt.exceptionOrNull()
            if (error is CancellationException) throw error
            lastError = error ?: lastError
        }

        Result.failure(lastError)
    }

    private suspend fun downloadAndVerifyFromUrl(
        downloadUrl: String,
        release: RemoteReleaseInfo,
        targetDir: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Result<File> {
        if (!isAllowedUrl(downloadUrl, allowDebugCleartext)) {
            return Result.failure(SecurityException("Only HTTPS downloads are allowed."))
        }

        val safeVersion = release.version.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val partFile = File(targetDir, "update.apk.part")
        val finalFile = File(targetDir, "update-$safeVersion.apk")
        if (partFile.exists()) partFile.delete()

        var connection: HttpURLConnection? = null
        return try {
            val opened = openConnectionWithRedirects(
                initialUrl = downloadUrl,
                headers = mapOf(
                    "Cache-Control" to "no-cache",
                    "Pragma" to "no-cache",
                    "User-Agent" to USER_AGENT,
                ),
                allowCleartext = allowDebugCleartext,
            )
            connection = opened.connection

            if (opened.responseCode != HttpURLConnection.HTTP_OK) {
                return Result.failure(
                    IllegalStateException("Download failed with HTTP ${opened.responseCode}."),
                )
            }

            val contentLength = connection.contentLengthLong
            val expectedSize = release.apkSizeBytes ?: contentLength.takeIf { it > 0L } ?: -1L
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(16 * 1024)
            var totalRead = 0L

            connection.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        totalRead += read
                        onProgress(totalRead, expectedSize)
                    }
                    output.fd.sync()
                }
            }

            if (totalRead <= 0L) {
                partFile.delete()
                return Result.failure(IllegalStateException("Downloaded APK is empty."))
            }
            if (contentLength > 0L && totalRead != contentLength) {
                partFile.delete()
                return Result.failure(
                    IllegalStateException("Incomplete download ($totalRead of $contentLength bytes)."),
                )
            }
            if (release.apkSizeBytes != null && totalRead != release.apkSizeBytes) {
                partFile.delete()
                return Result.failure(
                    IllegalStateException("APK size mismatch ($totalRead vs ${release.apkSizeBytes})."),
                )
            }
            if (!hasZipMagic(partFile)) {
                partFile.delete()
                return Result.failure(
                    IllegalStateException("Downloaded file is not a valid APK archive (possible captive portal)."),
                )
            }

            val computedSha = digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
            val expectedSha = release.sha256?.trim()?.lowercase(Locale.ROOT)
            if (!expectedSha.isNullOrBlank() && computedSha != expectedSha) {
                partFile.delete()
                return Result.failure(SecurityException("APK SHA-256 verification failed."))
            }

            targetDir.listFiles()?.forEach { file ->
                if (file != partFile && file.name.endsWith(".apk")) file.delete()
            }
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            Result.success(finalFile)
        } catch (e: CancellationException) {
            partFile.delete()
            throw e
        } catch (e: Exception) {
            partFile.delete()
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    private fun openConnectionWithRedirects(
        initialUrl: String,
        headers: Map<String, String>,
        allowCleartext: Boolean,
    ): OpenedConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            if (!isAllowedUrl(currentUrl, allowCleartext)) {
                val scheme = runCatching { URL(currentUrl).protocol }.getOrDefault("invalid")
                throw SecurityException("Refused non-HTTPS redirect ($scheme).")
            }

            val parsedUrl = URL(currentUrl)
            val conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                useCaches = false
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }

            val code = conn.responseCode
            if (code in REDIRECT_STATUS_CODES) {
                val location = conn.getHeaderField("Location")?.trim()
                conn.disconnect()
                if (location.isNullOrEmpty()) {
                    throw IOException("Redirect response missing Location header (HTTP $code).")
                }
                if (hop == MAX_REDIRECTS) {
                    throw IOException("Too many redirects (max $MAX_REDIRECTS).")
                }
                currentUrl = URL(parsedUrl, location).toString()
                continue
            }

            return OpenedConnection(conn, currentUrl, code)
        }
        throw IOException("Too many redirects (max $MAX_REDIRECTS).")
    }

    private fun readUtf8BodyBounded(connection: HttpURLConnection): String {
        return connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
            val buf = CharArray(8192)
            val sb = StringBuilder()
            while (true) {
                val n = reader.read(buf)
                if (n < 0) break
                if (sb.length + n > MAX_MANIFEST_BYTES) {
                    throw IOException("Update metadata response exceeded size limit.")
                }
                sb.append(buf, 0, n)
            }
            sb.toString()
        }
    }

    private fun httpErrorException(code: Int, source: String): IllegalStateException {
        val message = when (code) {
            403 -> if (source.contains("Drive", ignoreCase = true)) {
                "Google Drive access denied (HTTP 403)."
            } else {
                "GitHub rate limit exceeded (HTTP 403)."
            }

            404 -> "Could not find $source (HTTP 404)."
            in 500..599 -> "Server error checking updates (HTTP $code)."
            else -> "Update check failed (HTTP $code)."
        }
        return IllegalStateException(message)
    }

    private data class OpenedConnection(
        val connection: HttpURLConnection,
        val finalUrl: String,
        val responseCode: Int,
    )

    private sealed interface FetchOutcome {
        data class Found(val release: RemoteReleaseInfo) : FetchOutcome
        data object NotFound : FetchOutcome
        data class HttpError(val code: Int, val source: String) : FetchOutcome
        data class InvalidPayload(val source: String) : FetchOutcome
        data class NetworkError(val cause: Exception) : FetchOutcome
    }

    companion object {
        const val DEFAULT_GITHUB_OWNER = "larxe1"
        const val DEFAULT_GITHUB_REPO = "PokeDeck"
        const val DEFAULT_APK_ASSET_NAME = "PokeDeck-arm64-v8a.apk"
        const val DEFAULT_DRIVE_VERSION_JSON_FILE_ID = "1dvozYjBz0BcJkVccFuaMb8MQOIY91dxE"
        const val DEFAULT_DRIVE_APK_FILE_ID = "1s62rQNjd_n4eW7zJIqYotCyn7S0aYV3u"

        private const val USER_AGENT = "PokeDeck-Updater/1.0"
        private const val MAX_REDIRECTS = 5
        private const val MAX_MANIFEST_BYTES = 1_000_000
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 15_000
        private const val DEFAULT_READ_TIMEOUT_MS = 60_000

        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val DRIVE_FILE_ID_REGEX = Regex("^[A-Za-z0-9_-]+$")
        private val json = Json { ignoreUnknownKeys = true }

        internal fun isValidDriveFileId(fileId: String): Boolean =
            fileId.isNotBlank() && DRIVE_FILE_ID_REGEX.matches(fileId)

        internal fun driveDirectDownloadUrl(fileId: String, cacheBust: Boolean = false): String {
            val base = "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
            return if (cacheBust) "$base&t=${System.currentTimeMillis()}" else base
        }

        internal fun isAllowedLocalDebugHost(host: String): Boolean =
            host == "10.0.2.2" || host == "127.0.0.1"

        internal fun isAllowedLocalDebugUrl(url: String): Boolean {
            val parsed = runCatching { URL(url) }.getOrNull() ?: return false
            if (!parsed.protocol.equals("http", ignoreCase = true)) return false
            if (parsed.userInfo != null) return false
            return isAllowedLocalDebugHost(parsed.host.orEmpty())
        }

        internal fun isAllowedUrl(url: String, allowDebugCleartext: Boolean): Boolean {
            val parsed = runCatching { URL(url) }.getOrNull() ?: return false
            if (parsed.protocol.equals("https", ignoreCase = true)) return true
            return allowDebugCleartext && isAllowedLocalDebugUrl(url)
        }

        internal fun isValidAssetName(name: String): Boolean =
            name.isNotBlank() &&
                !name.any { it.isWhitespace() || it.isISOControl() } &&
                !name.contains('/') &&
                !name.contains('\\') &&
                !name.contains("..")

        internal fun isNewerRelease(
            remote: RemoteReleaseInfo,
            currentVersion: String,
            currentBuild: Long,
        ): Boolean =
            remote.build > currentBuild ||
                (remote.build == currentBuild && compareSemver(remote.version, currentVersion) > 0) ||
                (remote.build <= 0L && compareSemver(remote.version, currentVersion) > 0)

        internal fun compareSemver(a: String, b: String): Int {
            val pa = a.removePrefix("v").split("-", "+").first().split(".").map { it.toIntOrNull() ?: 0 }
            val pb = b.removePrefix("v").split("-", "+").first().split(".").map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(pa.size, pb.size)
            for (i in 0 until maxLen) {
                val va = pa.getOrElse(i) { 0 }
                val vb = pb.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        internal fun parseVersionManifestJson(
            body: String,
            owner: String = DEFAULT_GITHUB_OWNER,
            repo: String = DEFAULT_GITHUB_REPO,
            defaultAssetName: String = DEFAULT_APK_ASSET_NAME,
            driveApkFileId: String = DEFAULT_DRIVE_APK_FILE_ID,
            allowCleartextDownloadUrl: Boolean = false,
            isDriveMirror: Boolean = false,
            sourceId: String = if (isDriveMirror) "google_drive" else "github_cdn",
        ): RemoteReleaseInfo? {
            if (body.isBlank() || body.trimStart().startsWith("<")) return null
            val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val version = obj.optString("version")?.removePrefix("v")?.trim().orEmpty()
            if (version.isEmpty()) return null

            val build = obj.optLong("build")?.takeIf { it > 0L }
                ?: obj.optLong("versionCode")
                ?: obj.optLong("build")
                ?: 0L

            val explicitAssetName = obj.optString("apkAssetName")?.trim().orEmpty()
                .ifBlank { obj.optString("apkAsset")?.trim().orEmpty() }
            val assetName = explicitAssetName.ifBlank { defaultAssetName }
            if (!isValidAssetName(assetName)) return null

            val sizeBytes = obj.optLong("apkSizeBytes")?.takeIf { it > 0L }
            val sha256 = obj.optString("sha256")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val notes = obj.optString("releaseNotes")?.trim().orEmpty()
                .ifBlank { obj.optString("notes")?.trim().orEmpty() }

            val overrideDownloadUrl = if (allowCleartextDownloadUrl) {
                obj.optString("apkDownloadUrl")?.trim()?.takeIf { it.isNotEmpty() }
            } else {
                null
            }
            val manifestDriveId = obj.optString("driveApkFileId")?.trim().orEmpty()
            val resolvedDriveId = manifestDriveId.ifBlank { driveApkFileId }
            val githubApkUrl = "https://github.com/$owner/$repo/releases/download/v$version/$assetName"

            val downloadUrl: String
            val fallbackDownloadUrl: String?
            if (overrideDownloadUrl != null) {
                downloadUrl = overrideDownloadUrl
                fallbackDownloadUrl = null
            } else if (isDriveMirror) {
                if (!isValidDriveFileId(resolvedDriveId)) return null
                downloadUrl = driveDirectDownloadUrl(resolvedDriveId)
                fallbackDownloadUrl = githubApkUrl
            } else {
                downloadUrl = githubApkUrl
                fallbackDownloadUrl = resolvedDriveId
                    .takeIf { isValidDriveFileId(it) }
                    ?.let { driveDirectDownloadUrl(it) }
            }

            return RemoteReleaseInfo(
                version = version,
                build = build,
                releaseNotes = notes,
                apkAssetName = assetName,
                apkDownloadUrl = downloadUrl,
                apkSizeBytes = sizeBytes,
                sha256 = sha256,
                fallbackDownloadUrl = fallbackDownloadUrl,
                source = sourceId,
            )
        }

        internal fun parseGitHubApiReleaseJson(
            body: String,
            owner: String = DEFAULT_GITHUB_OWNER,
            repo: String = DEFAULT_GITHUB_REPO,
            driveApkFileId: String = DEFAULT_DRIVE_APK_FILE_ID,
        ): RemoteReleaseInfo? {
            if (body.isBlank() || body.trimStart().startsWith("<")) return null
            val obj = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
            val tag = obj.optString("tag_name")?.trim().orEmpty()
            if (tag.isEmpty()) return null
            val version = tag.removePrefix("v").trim()
            if (version.isEmpty()) return null
            val assets = obj["assets"] as? JsonArray ?: return null

            for (element in assets) {
                val asset = element as? JsonObject ?: continue
                val name = asset.optString("name")?.trim().orEmpty()
                if (!name.endsWith(".apk", ignoreCase = true) || !isValidAssetName(name)) continue
                val sizeBytes = asset.optLong("size")?.takeIf { it > 0L }
                val pinnedUrl = "https://github.com/$owner/$repo/releases/download/$tag/$name"
                val driveFallback = driveApkFileId
                    .takeIf { isValidDriveFileId(it) }
                    ?.let { driveDirectDownloadUrl(it) }
                return RemoteReleaseInfo(
                    version = version,
                    build = 0L,
                    releaseNotes = obj.optString("body")?.trim().orEmpty(),
                    apkAssetName = name,
                    apkDownloadUrl = pinnedUrl,
                    apkSizeBytes = sizeBytes,
                    sha256 = null,
                    fallbackDownloadUrl = driveFallback,
                    source = "github_api",
                )
            }
            return null
        }

        internal fun hasZipMagic(file: File): Boolean {
            if (!file.isFile || file.length() < 4L) return false
            return file.inputStream().use { input ->
                val header = ByteArray(4)
                if (input.read(header) != 4) return false
                header[0] == 0x50.toByte() &&
                    header[1] == 0x4B.toByte() &&
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }

        internal fun computeSha256Hex(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read == -1) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun JsonObject.optString(key: String): String? {
            val element: JsonElement = this[key] ?: return null
            if (element is JsonNull) return null
            return (element as? JsonPrimitive)?.contentOrNull
        }

        private fun JsonObject.optLong(key: String): Long? {
            val element: JsonElement = this[key] ?: return null
            if (element is JsonNull) return null
            val primitive = element as? JsonPrimitive ?: return null
            return primitive.longOrNull ?: primitive.contentOrNull?.trim()?.toLongOrNull()
        }
    }
}
