package com.pogooverlay.app.core.data

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

class PokemonRepository(
    context: Context
) {
    private val appContext = context.applicationContext

    private val loaded = AtomicBoolean(false)

    private val _species = MutableStateFlow<List<PokemonSpecies>>(emptyList())
    val species: StateFlow<List<PokemonSpecies>> = _species.asStateFlow()

    private val _activeRaids = MutableStateFlow<List<RaidBossEntry>>(emptyList())
    val activeRaids: StateFlow<List<RaidBossEntry>> = _activeRaids.asStateFlow()

    private val _lastRaidsRefreshEpochMs = MutableStateFlow<Long?>(null)
    val lastRaidsRefreshEpochMs: StateFlow<Long?> = _lastRaidsRefreshEpochMs.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile
    private var cachedMatcher: PokemonNameMatcher? = null

    @Volatile
    private var lastAttemptEpochMs: Long = 0L

    fun ensureLoaded() {
        if (!loaded.compareAndSet(false, true)) return

        try {
            val speciesJson = appContext.assets.open(POKEMON_DB_ASSET).bufferedReader().use { it.readText() }
            val parsedSpecies = raidJson.decodeFromString<List<PokemonSpecies>>(speciesJson)
            _species.value = parsedSpecies
            cachedMatcher = PokemonNameMatcher(parsedSpecies)
        } catch (e: Exception) {
            _lastError.value = "Failed to load bundled Pokédex: ${e.message}"
        }

        val cacheFile = File(appContext.filesDir, RAIDS_CACHE_FILENAME)
        val loadedFromCache = if (cacheFile.exists() && cacheFile.length() > 0L) {
            runCatching {
                val cachedText = AtomicFile(cacheFile).readFully().decodeToString()
                val (raidsRaw, savedTimestamp) = unpackRaidsCache(cachedText, cacheFile.lastModified())
                val parsed = parseValidRaids(raidsRaw)
                _activeRaids.value = parsed
                _lastRaidsRefreshEpochMs.value = savedTimestamp
                parsed.isNotEmpty()
            }.getOrDefault(false)
        } else {
            false
        }

        if (!loadedFromCache) {
            runCatching {
                val fallbackText = appContext.assets.open(RAIDS_FALLBACK_ASSET).bufferedReader().use { it.readText() }
                _activeRaids.value = parseValidRaids(fallbackText)
            }.onFailure { e ->
                _lastError.value = "Failed to load fallback raids: ${e.message}"
            }
        }
    }

    suspend fun refreshLiveRaids(force: Boolean = true): Result<Int> = withContext(Dispatchers.IO) {
        ensureLoaded()
        val now = System.currentTimeMillis()
        if (!force) {
            val lastKnown = maxOf(lastAttemptEpochMs, _lastRaidsRefreshEpochMs.value ?: 0L)
            if (lastKnown > 0L && now - lastKnown in 0L until AUTO_REFRESH_COOLDOWN_MS) {
                return@withContext Result.success(_activeRaids.value.size)
            }
        }
        if (!_isRefreshing.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("Already refreshing raids"))
        }
        lastAttemptEpochMs = now
        try {
            val rawBody = fetchRaidsJson(SCRAPEDDUCK_RAIDS_URL)
            val parsed = parseValidRaids(rawBody)
            require(parsed.isNotEmpty()) {
                "Invalid raid list. Keeping previous data."
            }
            val fetchedAt = System.currentTimeMillis()
            val envelope = raidJson.encodeToString(RaidsCacheEnvelope(fetchedAt, rawBody))
            val cache = AtomicFile(File(appContext.filesDir, RAIDS_CACHE_FILENAME))
            val output = cache.startWrite()
            try {
                output.write(envelope.encodeToByteArray())
                cache.finishWrite(output)
            } catch (error: Exception) {
                cache.failWrite(output)
                throw error
            }
            _activeRaids.value = parsed
            _lastRaidsRefreshEpochMs.value = fetchedAt
            _lastError.value = null
            Result.success(parsed.size)
        } catch (e: Exception) {
            _lastError.value = e.message ?: "Unable to refresh live raid list"
            Result.failure(e)
        } finally {
            _isRefreshing.value = false
        }
    }

    fun getMatcher(): PokemonNameMatcher {
        ensureLoaded()
        return cachedMatcher ?: PokemonNameMatcher(_species.value).also { cachedMatcher = it }
    }

    private fun fetchRaidsJson(initialUrl: String): String {
        var current = URL(initialUrl)
        var hops = 0
        while (true) {
            require(current.protocol.equals("https", ignoreCase = true)) { "HTTPS required" }
            val connection = (current.openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = false
                connectTimeout = NETWORK_TIMEOUT_MS
                readTimeout = NETWORK_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "PokeDeck/0.3.0 (Android)")
            }
            try {
                val code = connection.responseCode
                if (code in setOf(301, 302, 303, 307, 308)) {
                    require(hops < MAX_REDIRECTS) { "Too many redirects" }
                    val location = connection.getHeaderField("Location")?.trim()
                    require(!location.isNullOrEmpty()) { "Redirect missing Location header" }
                    val next = URL(current, location)
                    require(next.protocol.equals("https", ignoreCase = true)) { "Redirect must remain HTTPS" }
                    current = next
                    hops++
                    continue
                }
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code while refreshing live raids")
                }
                return connection.inputStream.use { input ->
                    val buf = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        require(total <= MAX_RESPONSE_BYTES) { "Raid response too large" }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray().decodeToString()
                }
            } finally {
                connection.disconnect()
            }
        }
    }

    @Serializable
    internal data class RaidsCacheEnvelope(
        val fetchedAtEpochMs: Long = 0L,
        val raidsJson: String = ""
    )

    @Serializable
    private data class ScrapedDuckRaidDto(
        val name: String = "",
        val tier: String = "",
        val canBeShiny: Boolean = false,
        val types: List<ScrapedDuckTypeDto> = emptyList(),
        val combatPower: ScrapedDuckCombatPowerDto? = null
    )

    @Serializable
    private data class ScrapedDuckTypeDto(
        val name: String = ""
    )

    @Serializable
    private data class ScrapedDuckCombatPowerDto(
        val normal: ScrapedDuckRangeDto? = null,
        val boosted: ScrapedDuckRangeDto? = null
    )

    @Serializable
    private data class ScrapedDuckRangeDto(
        val min: Int? = null,
        val max: Int? = null
    )

    companion object {
        private const val POKEMON_DB_ASSET = "pokemon_db.json"
        private const val RAIDS_FALLBACK_ASSET = "raids_fallback.json"
        private const val RAIDS_CACHE_FILENAME = "raids_cache.json"
        private const val SCRAPEDDUCK_RAIDS_URL =
            "https://raw.githubusercontent.com/bigfoott/ScrapedDuck/data/raids.min.json"
        private const val NETWORK_TIMEOUT_MS = 10_000
        private const val MAX_RESPONSE_BYTES = 1_000_000
        private const val MAX_REDIRECTS = 5
        private const val AUTO_REFRESH_COOLDOWN_MS = 5L * 60L * 1000L

        internal val raidJson = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        internal fun unpackRaidsCache(cachedText: String, fileLastModified: Long): Pair<String, Long?> {
            val trimmed = cachedText.trimStart()
            if (trimmed.startsWith("{")) {
                val env = raidJson.decodeFromString<RaidsCacheEnvelope>(trimmed)
                val ts = env.fetchedAtEpochMs.takeIf { it > 0L } ?: fileLastModified.takeIf { it > 0L }
                return env.raidsJson to ts
            }
            return cachedText to fileLastModified.takeIf { it > 0L }
        }

        internal fun parseValidRaids(rawJson: String): List<RaidBossEntry> {
            val dtos = raidJson.decodeFromString<List<ScrapedDuckRaidDto>>(rawJson)
            return dtos.mapNotNull { dto ->
                val name = dto.name.trim()
                val tier = dto.tier.trim()
                val types = dto.types.mapNotNull { t ->
                    t.name.trim().lowercase().takeIf { it.isNotEmpty() }
                }
                if (name.isEmpty() || tier.isBlank() || types.isEmpty()) return@mapNotNull null

                val cpMin = dto.combatPower?.normal?.min
                val cpMax = dto.combatPower?.normal?.max
                if (cpMin != null || cpMax != null) {
                    if (cpMin == null || cpMax == null || cpMin <= 0 || cpMax <= 0 || cpMin > cpMax) {
                        return@mapNotNull null
                    }
                }

                val boostedCpMin = dto.combatPower?.boosted?.min
                val boostedCpMax = dto.combatPower?.boosted?.max
                if (boostedCpMin != null || boostedCpMax != null) {
                    if (boostedCpMin == null || boostedCpMax == null ||
                        boostedCpMin <= 0 || boostedCpMax <= 0 || boostedCpMin > boostedCpMax
                    ) {
                        return@mapNotNull null
                    }
                }

                RaidBossEntry(
                    name = name,
                    tier = tier,
                    types = types,
                    cpMin = cpMin,
                    cpMax = cpMax,
                    boostedCpMin = boostedCpMin,
                    boostedCpMax = boostedCpMax,
                    canBeShiny = dto.canBeShiny
                )
            }
        }
    }
}
