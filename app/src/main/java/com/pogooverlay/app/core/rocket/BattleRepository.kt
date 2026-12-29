package com.pogooverlay.app.core.rocket

import android.content.Context
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.time.Instant
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

private const val MIRROR = "https://pokelitee.github.io/leak-duck/"
private const val TRAINER = "https://pogoapi.net/api/v1/pvp_"
const val BUNDLE_REV = "2026-10-12T17:30:07Z"
private const val BUNDLE_CHECK = "2026-12-27T00:00:00Z"
private const val MAX_RESPONSE_BYTES = 1_000_000
private const val MAX_REDIRECTS = 5
private const val CLOCK_SKEW_MS = 86_400_000L
private const val FRESH_WINDOW_MS = 30L * 86_400_000L
private const val AUTO_REFRESH_COOLDOWN_MS = 5L * 60L * 1000L
private const val USER_AGENT = "PokeDeck/0.3.0 (Android)"

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(Locale.ROOT, it) }

data class BattleSources(
    val lineups: Lineups = emptyMap(),
    val revision: String = BUNDLE_REV,
    val downloaded: Long? = null,
    val trainer: TrainerMoves? = null,
    val movesDownloaded: Long? = null,
    val refreshing: Boolean = false,
    val message: String? = null
) {
    // Local confidence window, not a predicted in-game rotation date.
    fun current(now: Long): Boolean {
        if (lineups.isEmpty()) return false
        val basis = if (revision == BUNDLE_REV) BUNDLE_CHECK else revision
        val basisMs = runCatching { Instant.parse(basis).toEpochMilli() }.getOrNull() ?: return false
        return now - basisMs in -CLOCK_SKEW_MS..FRESH_WINDOW_MS
    }
}

@Serializable
private data class Snapshot(
    val first: String,
    val second: String,
    val time: Long,
    val rawSha256: String? = null
)

class BattleRepository(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val state = MutableStateFlow(BattleSources(refreshing = true))
    val sources = state.asStateFlow()
    private val json = BattleParsing.json
    @Volatile private var lastRefreshAttemptMs: Long = 0L

    private fun cache(name: String) = AtomicFile(File(appContext.filesDir, "battle-$name.json"))
    private fun asset(name: String) = appContext.assets.open("$name.json").bufferedReader().use { it.readText() }

    private val initJob: Job = scope.launch {
        val roster = runCatching {
            val snap = read("roster")
            val digest = snap.rawSha256 ?: sha256Hex(snap.first.encodeToByteArray())
            parseRoster(snap.first, digest, snap.second, snap.time)
        }.getOrElse {
            runCatching { BattleSources(lineups = BattleParsing.lineups(asset("rocket_lineups"))) }
                .getOrDefault(BattleSources())
        }
        val cached = runCatching {
            read("trainer").let { it.time to BattleParsing.trainerMoves(it.first, it.second) }
        }.getOrNull()
        val moves = cached?.second ?: runCatching {
            BattleParsing.trainerMoves(asset("trainer_fast"), asset("trainer_charged"))
        }.getOrNull()
        state.value = roster.copy(trainer = moves, movesDownloaded = cached?.first, refreshing = false)
    }

    private fun read(name: String) = json.decodeFromString<Snapshot>(cache(name).readFully().decodeToString())

    private fun save(name: String, snapshot: Snapshot) {
        val file = cache(name)
        val stream = file.startWrite()
        try {
            stream.write(json.encodeToString(snapshot).encodeToByteArray())
            file.finishWrite(stream)
        } catch (ex: Exception) {
            file.failWrite(stream)
            throw ex
        }
    }

    private fun parseRoster(rawText: String, rawDigest: String, manifestText: String, time: Long): BattleSources {
        val info = json.parseToJsonElement(manifestText).jsonObject.getValue("files")
            .jsonObject.getValue("rocket_lineups.json").jsonObject
        val rev = info.getValue("updated_at").jsonPrimitive.content
        val revInstant = runCatching { Instant.parse(rev) }.getOrNull()
            ?: throw IllegalArgumentException("Invalid revision timestamp")
        val currentRevInstant = runCatching { Instant.parse(state.value.revision) }.getOrNull()
        if (currentRevInstant != null) {
            require(revInstant >= currentRevInstant) { "Revision moved backwards" }
        }
        require(revInstant.toEpochMilli() <= time + CLOCK_SKEW_MS) { "Revision timestamp too far in future" }
        val expectedDigest = info.getValue("sha256").jsonPrimitive.content.lowercase(Locale.ROOT)
        require(rawDigest.lowercase(Locale.ROOT) == expectedDigest) { "Manifest digest mismatch" }
        val data = BattleParsing.lineups(rawText)
        if (rev == BUNDLE_REV) require(data == BattleParsing.lineups(asset("rocket_lineups")))
        return BattleSources(data, rev, time)
    }

    suspend fun refreshIfStale() = refresh(force = false)

    suspend fun refresh(force: Boolean = true): Unit = withContext(Dispatchers.IO) {
        initJob.join()
        val now = System.currentTimeMillis()
        if (!force) {
            val lastAttempt = lastRefreshAttemptMs
            if (lastAttempt > 0L && now - lastAttempt in 0L until AUTO_REFRESH_COOLDOWN_MS) {
                return@withContext
            }
            val current = state.value
            val downloaded = current.downloaded
            val movesDownloaded = current.movesDownloaded
            if (downloaded != null && movesDownloaded != null &&
                now - downloaded in 0L until AUTO_REFRESH_COOLDOWN_MS &&
                now - movesDownloaded in 0L until AUTO_REFRESH_COOLDOWN_MS
            ) {
                return@withContext
            }
        }
        val old = state.value
        if (old.refreshing || !state.compareAndSet(old, old.copy(refreshing = true, message = null))) {
            return@withContext
        }
        lastRefreshAttemptMs = now
        try {
            val roster = runCatching {
                val manifestBytes = fetchBytes(MIRROR + "manifest.json")
                val manifestText = manifestBytes.decodeToString()
                val rawBytes = fetchBytes(MIRROR + "rocket_lineups.json")
                val rawDigest = sha256Hex(rawBytes)
                val rawText = rawBytes.decodeToString()
                val timestamp = System.currentTimeMillis()
                val parsed = parseRoster(rawText, rawDigest, manifestText, timestamp)
                save("roster", Snapshot(rawText, manifestText, timestamp, rawDigest))
                parsed
            }.getOrNull()
            val moves = runCatching {
                val fastText = fetchBytes(TRAINER + "fast_moves.json").decodeToString()
                val chargedText = fetchBytes(TRAINER + "charged_moves.json").decodeToString()
                val timestamp = System.currentTimeMillis()
                val trainer = BattleParsing.trainerMoves(fastText, chargedText)
                save("trainer", Snapshot(fastText, chargedText, timestamp))
                trainer to timestamp
            }.getOrNull()
            val failed = listOfNotNull(
                if (roster == null) "lineups" else null,
                if (moves == null) "moves" else null
            )
            state.value = (roster ?: old).copy(
                trainer = moves?.first ?: old.trainer,
                movesDownloaded = moves?.second ?: old.movesDownloaded,
                refreshing = false,
                message = if (failed.isEmpty()) "Both feeds checked." else
                    "Could not update " + failed.joinToString(" or ") + ". Kept previous data."
            )
        } catch (ce: CancellationException) {
            state.value = state.value.copy(refreshing = false)
            throw ce
        } catch (_: Exception) {
            state.value = old.copy(
                refreshing = false,
                message = "Could not update battle data. Kept previous data."
            )
        }
    }

    private fun fetchBytes(initialUrl: String): ByteArray {
        var current = URL(initialUrl)
        var hops = 0
        while (true) {
            require(current.protocol.equals("https", ignoreCase = true)) { "HTTPS required" }
            val conn = current.openConnection() as HttpsURLConnection
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 6000
                conn.readTimeout = 7000
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", USER_AGENT)
                conn.setRequestProperty("Accept", "application/json")
                val code = conn.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    require(hops < MAX_REDIRECTS) { "Too many redirects" }
                    val location = conn.getHeaderField("Location")?.trim()
                    require(!location.isNullOrEmpty()) { "Redirect missing Location header" }
                    val next = URL(current, location)
                    require(next.protocol.equals("https", ignoreCase = true)) { "Redirect must remain HTTPS" }
                    current = next
                    hops++
                    continue
                }
                require(code in 200..299) { "HTTP $code" }
                val declaredLength = conn.contentLengthLong
                if (declaredLength > MAX_RESPONSE_BYTES) {
                    throw IllegalArgumentException("Response exceeds 1 MB cap")
                }
                return conn.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_RESPONSE_BYTES) { "Response exceeds 1 MB cap" }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
