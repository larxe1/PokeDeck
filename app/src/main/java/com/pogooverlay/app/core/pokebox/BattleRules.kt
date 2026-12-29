package com.pogooverlay.app.core.pokebox

import com.pogooverlay.app.core.data.*
import com.pogooverlay.app.core.data.PokemonType.*

private val MEGA_WORD_REGEX = Regex("""\bmega\b""")
private val PRIMAL_WORD_REGEX = Regex("""\bprimal\b""")
private val ID_SEPARATOR_REGEX = Regex("[_-]+")

enum class GameWeather(val label: String, vararg types: PokemonType) {
    UNKNOWN("Unknown"),
    SUNNY("Sunny / Clear", GRASS, FIRE, GROUND),
    RAIN("Rain", WATER, ELECTRIC, BUG),
    PARTLY("Partly cloudy", NORMAL, ROCK),
    CLOUDY("Cloudy", FAIRY, FIGHTING, POISON),
    WIND("Windy", FLYING, DRAGON, PSYCHIC),
    SNOW("Snow", ICE, STEEL),
    FOG("Fog", DARK, GHOST);

    val boosted = types.toSet()

    fun catchRange(raid: RaidBossEntry, isShadow: Boolean = false): String {
        val floorNote = if (isShadow) " (IV floor 6/6/6+)" else ""
        val normal = if (raid.cpMin != null && raid.cpMax != null) "Lv 20: ${raid.cpMin}–${raid.cpMax}" else null
        val boost = if (raid.boostedCpMin != null && raid.boostedCpMax != null)
            "Lv 25: ${raid.boostedCpMin}–${raid.boostedCpMax}" else null
        val types = raid.types.mapNotNull { PokemonType.fromApiKey(it) }
        val base = when {
            this == UNKNOWN || types.isEmpty() -> listOfNotNull(normal, boost).joinToString(" / ")
            types.any { it in boosted } -> when {
                boost != null -> boost
                normal != null -> "$normal (weather-boosted Lv 25 CP unavailable)"
                else -> ""
            }
            else -> normal.orEmpty()
        }
        return if (base.isEmpty()) "" else base + floorNote
    }
}

enum class Format(val label: String) {
    RAID("Raid"), SHADOW("Shadow"), SUPER("Super Mega"), MAX("Max")
}

data class BattleSettings(
    val format: Format = Format.RAID,
    val tier: Int = 5,
    val weather: GameWeather = GameWeather.UNKNOWN
) {
    val standard get() = format == Format.RAID

    companion object {
        fun infer(description: String): BattleSettings {
            val label = description.lowercase().replace(ID_SEPARATOR_REGEX, " ")
            val format = when {
                "super mega" in label -> Format.SUPER
                "shadow" in label -> Format.SHADOW
                "dynamax" in label || "gigantamax" in label || "max battle" in label || "g max" in label -> Format.MAX
                else -> Format.RAID
            }
            val explicit = Regex("""\b(?:tier\s*|t)?([13456])(?:\s*star|★|\b)""")
                .find(label)?.groupValues?.get(1)?.toInt()
            val tier = when {
                PRIMAL_WORD_REGEX.containsMatchIn(label) || explicit == 6 || "mega legendary" in label -> 6
                MEGA_WORD_REGEX.containsMatchIn(label) -> 4
                explicit != null -> explicit
                else -> 5
            }
            return BattleSettings(format, tier)
        }
    }
}

enum class MaxForm(val label: String) { NONE("Not confirmed"), DYNAMAX("Dynamax"), GIGANTAMAX("Gigantamax") }

fun PokemonSpecies.crowned() = speciesId in setOf("zacian_crowned_sword", "zamazenta_crowned_shield")

fun PokemonSpecies.crownedMaxAttackName(): String? = when (speciesId) {
    "zacian_crowned_sword" -> "Behemoth Blade"
    "zamazenta_crowned_shield" -> "Behemoth Bash"
    else -> null
}

fun PokemonSpecies.isPrimal(): Boolean {
    val normalizedId = speciesId.lowercase().replace(ID_SEPARATOR_REGEX, " ")
    return "primal" in tags || PRIMAL_WORD_REGEX.containsMatchIn(normalizedId)
}

fun PokemonSpecies.isMegaOrPrimal(): Boolean {
    val normalizedId = speciesId.lowercase().replace(ID_SEPARATOR_REGEX, " ")
    return "mega" in tags ||
        "primal" in tags ||
        MEGA_WORD_REGEX.containsMatchIn(normalizedId) ||
        PRIMAL_WORD_REGEX.containsMatchIn(normalizedId)
}

fun PokemonSpecies.megaBoostTypes(): Set<PokemonType> = when (speciesId) {
    "kyogre_primal" -> GameWeather.RAIN.boosted
    "groudon_primal" -> GameWeather.SUNNY.boosted
    "rayquaza_mega" -> GameWeather.WIND.boosted
    else -> parsedTypes().toSet()
}

data class MaxMember(val saved: SavedPokemon, val species: PokemonSpecies, val attack: PokemonType?, val tier: Int)
fun maxOptions(saved: List<SavedPokemon>, dex: Map<String, PokemonSpecies>, moves: Map<String, MoveData>,
               boss: PokemonSpecies): List<MaxMember> = saved.distinctBy { it.id }.mapNotNull { mon ->
    val sp = dex[mon.speciesId] ?: return@mapNotNull null
    if (mon.isShadow || sp.isMegaOrPrimal()) return@mapNotNull null
    val attack = when {
        sp.crowned() -> STEEL
        mon.maxForm == MaxForm.GIGANTAMAX -> mon.gMaxType?.let { PokemonType.fromApiKey(it) }
        mon.maxForm == MaxForm.DYNAMAX -> moves[mon.fastMoveId]?.takeIf { it.isFast }?.let { PokemonType.fromApiKey(it.type) }
        else -> return@mapNotNull null
    }
    MaxMember(mon, sp, attack, attack?.let { a -> boss.parsedTypes().sumOf { TypeEffectivenessChart.singleTier(a, it) } } ?: 0)
}.sortedWith(compareByDescending<MaxMember> { it.tier }.thenByDescending { it.saved.cp })

fun megaMatches(mega: PokemonSpecies, targets: Collection<PokemonType>): Int {
    val boostTypes = mega.megaBoostTypes()
    return targets.count { it in boostTypes }
}
