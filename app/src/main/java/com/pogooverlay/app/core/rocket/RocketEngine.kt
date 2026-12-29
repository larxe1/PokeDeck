package com.pogooverlay.app.core.rocket

import com.pogooverlay.app.core.data.PokemonSpecies
import com.pogooverlay.app.core.data.PokemonType
import com.pogooverlay.app.core.data.TypeEffectivenessChart
import com.pogooverlay.app.core.pokebox.MoveData
import com.pogooverlay.app.core.pokebox.SavedPokemon
import java.text.Normalizer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private fun words(text: String) = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{M}+"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

private fun key(text: String) = words(text).replace(" ", "")

private val leaderContextRegex = Regex("\\b(?:team go rocket|rocket|leader|boss)\\b")
private val gruntContextRegex = Regex("\\b(?:grunt|team go rocket)\\b")
private val regionalForms = mapOf(
    "alolan" to "alolan", "alola" to "alolan",
    "galarian" to "galarian", "galar" to "galarian",
    "hisuian" to "hisuian", "hisui" to "hisuian",
    "paldean" to "paldean", "paldea" to "paldean"
)
private val nonTypingFormLabels = setOf("standard", "normal", "ordinary")
private const val SHIELD_VIABLE_CP = 1500

// The clue identifies a theme, never a particular species or gender.
enum class RocketClue(val title: String, val hint: String, val variant: String, val pattern: String) {
    NORMAL("Normal", "Normal does not mean weak", "Male", "normal (?:does not|does ?nt|doesn ?t) mean weak"),
    FIRE("Fire", "Fire breath", "Female", "f[i1l]re breath"),
    WATER("Water", "These waters are treacherous", "Both", "w[a4]t[ae]rs? (?:are )?treach[ec]r[o0]us"),
    ELECTRIC("Electric", "Get ready to be shocked", "Female", "be sh[o0]cked"),
    GRASS("Grass", "Don’t tangle with us", "Male", "tang[l1i]e w[i1l]th us"),
    ICE("Ice", "Frozen in your tracks", "Female", "frozen in your(?: tracks)?"),
    FIGHTING("Fighting", "Buff physique", "Female", "buff physique"),
    POISON("Poison", "Coiled and ready to strike", "Female", "coiled and ready|ready to strike"),
    GROUND("Ground", "Defeated into the ground", "Male", "defeated (?:(?:[i1l]n ?t[o0]) )?(?:the )?gr[o0]und"),
    FLYING("Flying", "Battle against my Flying-type Pokémon", "Female", "flying type(?: pokemon)?|against my flying"),
    PSYCHIC("Psychic", "Psychics that use unseen power", "Male", "scared of psychics|unseen power"),
    BUG("Bug", "My super bug Pokémon", "Male", "super bug"),
    ROCK("Rock", "Let’s rock and roll", "Male", "rock and roll"),
    GHOST("Ghost", "Ke…ke…ke…", "Male", "ke(?: ?ke){2,}"),
    DRAGON("Dragon", "ROAR! How’d that sound?", "Female", "r[o0]+a+r how ?d that sound|how ?d that sound"),
    DARK("Dark", "Wherever there is light, there is also shadow", "Female", "wherever there is light|there is also shadow"),
    STEEL("Steel", "No match for my iron will", "Male", "iron will"),
    FAIRY("Fairy", "Check out my cute Pokémon", "Female", "cute pokemon"),
    MIXED("Mixed team", "Winning is for winners / already won / get ready to be defeated", "Both",
        "winning is for winners|already won|get ready to be defeated(?! (?:[i1l]n ?t[o0])\\b)(?!.*\\bgr[o0]und\\b)"),
    DECOY("Decoy", "Fooled ya, twerp", "Decoy", "fooled (?:ya|you)(?: twerp)?|thought it was giovanni|decoy"),
    CLIFF("Cliff", "My strength comes from my loyalty", "", "strength comes from my loyalty"),
    ARLO("Arlo", "Learn your place in the world", "", "learn your place in the world"),
    SIERRA("Sierra", "I envy you", "", "i envy you"),
    GIOVANNI("Giovanni", "I will not tolerate your interference", "", "tolerate your interference");

    val type get() = PokemonType.fromApiKey(name)
    val usesShields get() = variant.isEmpty()
    val profiles: List<String> get() = when (this) {
        WATER -> listOf("Water-type Female Grunt", "Water-type Male Grunt")
        MIXED -> listOf("Male Grunt", "Female Grunt")
        DECOY -> listOf("Decoy Female Grunt")
        else -> if (usesShields) listOf(title) else listOf("$title-type $variant Grunt")
    }
    private val regex = Regex("\\b(?:" + pattern + ")\\b")

    companion object {
        private val leaderNameRegexes: Map<RocketClue, Regex> = mapOf(
            CLIFF to Regex("\\bcliff\\b"),
            ARLO to Regex("\\barlo\\b"),
            SIERRA to Regex("\\bsierra\\b"),
            GIOVANNI to Regex("\\bgiovanni\\b")
        )

        fun decode(raw: String): RocketClue? {
            val text = words(raw.take(6000))
            if (text.isEmpty()) return null
            val phraseMatches = entries.filter { it.regex.containsMatchIn(text) }
            // An unambiguous decoy clue wins even if a leader name or leader phrase appears in OCR noise.
            if (DECOY in phraseMatches && phraseMatches.all { it == DECOY || it.usesShields }) return DECOY
            val nameMatches = if (leaderContextRegex.containsMatchIn(text)) {
                leaderNameRegexes.filterValues { it.containsMatchIn(text) }.keys
            } else {
                emptySet()
            }
            val matches = (phraseMatches + nameMatches).distinct()
            val context = gruntContextRegex.containsMatchIn(text)
            if (matches.singleOrNull() == GHOST && !context) return null
            if (matches.isEmpty() && context) {
                return listOfNotNull(
                    DRAGON.takeIf { Regex("\\br[o0]+a+r\\b").containsMatchIn(text) },
                    WATER.takeIf { Regex("\\btreach[ec]r[o0]us\\b").containsMatchIn(text) },
                    ELECTRIC.takeIf { Regex("\\bsh[o0]cked\\b").containsMatchIn(text) }
                ).singleOrNull()
            }
            return matches.singleOrNull()
        }

        fun search(query: String, lineups: Lineups = emptyMap()): List<RocketClue> {
            val q = words(query)
            if (q.isEmpty()) return entries
            decode(query)?.let { return listOf(it) }
            return entries.filter { entry ->
                q in words(entry.title + " " + entry.hint + " " + entry.variant) ||
                    (lineups.isNotEmpty() && entry.profiles.any { profile ->
                        lineups[profile].orEmpty().any { slot ->
                            slot.pokemons.any { opp -> q in words(opp.name) }
                        }
                    })
            }
        }
    }
}

@Serializable data class Opponent(val name: String)
@Serializable data class RocketSlot(
    val slot: Int,
    val pokemons: List<Opponent>,
    @SerialName("is_encounter") val rescue: Boolean
)
typealias Lineups = Map<String, List<RocketSlot>>

@Serializable data class TrainerMove(
    val name: String,
    val type: String,
    @SerialName("energy_delta") val energy: Int,
    @SerialName("turn_duration") val turns: Int
)

data class TrainerMoves(val fast: Map<String, TrainerMove>, val charged: Map<String, TrainerMove>) {
    // Number of trainer-battle turns from zero energy. Never substitute raid values.
    fun firstCharge(fastMove: MoveData, chargedMove: MoveData): Int? {
        val fastKey = key(fastMove.displayName)
        val directFast = fast[fastKey]
        val isHiddenPower = fastMove.moveId.startsWith("HIDDEN_POWER_", ignoreCase = true) &&
            fastMove.moveId.endsWith("_FAST", ignoreCase = true)
        val usedHiddenPowerFallback = directFast == null && isHiddenPower
        val f = directFast ?: if (isHiddenPower) fast["hiddenpower"] else null
        val c = charged[key(chargedMove.displayName)] ?: return null
        if (f == null || f.energy <= 0 || f.turns <= 0 || c.energy >= 0) return null
        val fastTypeOk = if (usedHiddenPowerFallback) {
            PokemonType.fromApiKey(fastMove.type) != null
        } else {
            f.type.equals(fastMove.type, true)
        }
        if (!fastTypeOk || !c.type.equals(chargedMove.type, true)) return null
        return ((-c.energy + f.energy - 1) / f.energy) * f.turns
    }
}

object BattleParsing {
    val json = Json { ignoreUnknownKeys = true }
    fun lineups(raw: String): Lineups {
        val data = json.decodeFromString<Lineups>(raw).mapKeys { it.key.replace('\u00a0', ' ').trim() }
        val profiles = RocketClue.entries.flatMap { it.profiles }
        require(data.keys.containsAll(profiles)) { "Incomplete trainer list" }
        return profiles.associateWith { name ->
            val slots = data.getValue(name).sortedBy { it.slot }
            require(slots.map { it.slot } == listOf(1, 2, 3) && slots.any { it.rescue })
            require(slots.all { s -> s.pokemons.size in 1..12 &&
                s.pokemons.all { it.name.isNotBlank() && it.name.length <= 80 && it.name.none(Char::isISOControl) } })
            slots
        }
    }

    fun trainerMoves(fast: String, charged: String): TrainerMoves {
        fun parse(text: String, isFast: Boolean): Map<String, TrainerMove> {
            val result = json.decodeFromString<List<TrainerMove>>(text).filter {
                it.name.isNotBlank() && PokemonType.fromApiKey(it.type) != null &&
                    if (isFast) it.turns in 1..20 && it.energy in 1..100 else it.energy in -100..-1
            }.associateBy { key(it.name) }
            require(result.size >= if (isFast) 50 else 150) { "Incomplete move list" }
            return result
        }
        return TrainerMoves(parse(fast, true), parse(charged, false))
    }
}

data class ResolvedTargets(
    val resolved: List<Pair<String, List<PokemonType>>>,
    val unresolved: List<String>
) {
    val hasAny: Boolean get() = resolved.isNotEmpty()
    val complete: Boolean get() = resolved.isNotEmpty() && unresolved.isEmpty()
}

class RocketDex(species: Collection<PokemonSpecies>) {
    private val byName = species.associateBy { key(it.speciesName) }

    fun resolve(name: String): PokemonSpecies? {
        val prepped = name.replace("♀", " female ").replace("♂", " male ")
        val normalized = words(prepped)
        if (normalized.isEmpty()) return null

        byName[key(prepped)]?.let { return it }

        val parts = normalized.split(' ').filter { it.isNotEmpty() }
        // Strip Shadow/Purified prefixes that share base species typing in Rocket lineups.
        val stripped = if (parts.size >= 2 && parts.first() in setOf("shadow", "purified")) {
            parts.drop(1)
        } else {
            parts
        }
        val strippedText = stripped.joinToString(" ")
        byName[key(strippedText)]?.let { return it }

        // Handle regional prefix forms like "Alolan Vulpix" or "Galara/Hisui/Paldea".
        if (stripped.size >= 2) {
            regionalForms[stripped.first()]?.let { form ->
                val base = stripped.drop(1).joinToString("")
                byName[base + form]?.let { return it }
            }
            regionalForms[stripped.last()]?.let { form ->
                val base = stripped.dropLast(1).joinToString("")
                byName[base + form]?.let { return it }
            }
        }

        // Handle parenthesized non-typing labels such as "(Standard)".
        val parenStart = prepped.indexOf('(')
        val parenEnd = prepped.lastIndexOf(')')
        if (parenStart > 0 && parenEnd > parenStart) {
            val base = words(prepped.substring(0, parenStart))
            val label = words(prepped.substring(parenStart + 1, parenEnd))
            if (label in nonTypingFormLabels) {
                byName[key(base)]?.let { return it }
            }
            regionalForms[label]?.let { form ->
                byName[key(base) + form]?.let { return it }
            }
        }

        // Handle species stored only under a "*_standard" suffix (e.g. Darmanitan).
        if (strippedText == "darmanitan") {
            byName["darmanitanstandard"]?.let { return it }
        }
        return byName[key(strippedText) + "standard"]
    }

    fun resolveTargets(slots: List<RocketSlot>): ResolvedTargets {
        val resolved = mutableListOf<Pair<String, List<PokemonType>>>()
        val unresolved = mutableListOf<String>()
        for (slot in slots) {
            for (opp in slot.pokemons) {
                val types = resolve(opp.name)?.parsedTypes().orEmpty()
                if (types.isNotEmpty()) resolved.add(opp.name to types)
                else unresolved.add(opp.name)
            }
        }
        return ResolvedTargets(resolved, unresolved.distinct())
    }
}

data class Coverage(val type: PokemonType, val hits: Int, val doubles: Int, val missed: List<String>)
data class RocketPick(
    val mon: SavedPokemon,
    val species: PokemonSpecies,
    val fast: MoveData,
    val charged: MoveData?,
    val turns: Int?,
    val hits: Set<Int>,
    val fastHits: Set<Int> = hits,
    val chargedHits: Set<Int> = emptySet(),
    val chargedOnly: Boolean = false
)

object RocketAdvice {
    fun tier(attack: PokemonType, target: List<PokemonType>) =
        target.distinct().sumOf { TypeEffectivenessChart.singleTier(attack, it) }

    // Greedy complementary attacks, counting listed positions, not encounter odds.
    fun coverage(targets: List<Pair<String, List<PokemonType>>>): List<Coverage> {
        var remaining = targets
        val plan = mutableListOf<Coverage>()
        while (remaining.isNotEmpty() && plan.size < 3) {
            val best = PokemonType.entries.map { type ->
                val tiers = remaining.map { tier(type, it.second) }
                Coverage(type, tiers.count { it > 0 }, tiers.count { it >= 2 },
                    remaining.filterIndexed { i, _ -> tiers[i] <= 0 }.map { it.first })
            }.maxWith(compareBy<Coverage> { it.hits }.thenBy { it.doubles })
            if (best.hits == 0) break
            plan.add(best)
            remaining = remaining.filter { tier(best.type, it.second) <= 0 }
        }
        return plan
    }

    private data class Candidate(val pick: RocketPick, val defenseScore: Int)

    fun team(targets: List<List<PokemonType>>, box: List<SavedPokemon>, species: Map<String, PokemonSpecies>,
             moves: Map<String, MoveData>, trainer: TrainerMoves?, shields: Boolean): List<RocketPick> {
        val candidates = box.distinctBy { it.id }.mapNotNull { mon ->
            val sp = species[mon.speciesId] ?: return@mapNotNull null
            val fast = moves[mon.fastMoveId]?.takeIf { it.isFast } ?: return@mapNotNull null
            val fastAtk = PokemonType.fromApiKey(fast.type) ?: return@mapNotNull null
            val fastHits = targets.indices.filter { tier(fastAtk, targets[it]) > 0 }.toSet()

            val chargedOptions = listOfNotNull(moves[mon.chargedMove1Id], moves[mon.chargedMove2Id])
                .filterNot { it.isFast }
                .map { c ->
                    val cAtk = PokemonType.fromApiKey(c.type)
                    val cHits = if (cAtk != null) {
                        targets.indices.filter { tier(cAtk, targets[it]) > 0 }.toSet()
                    } else emptySet()
                    val turns = trainer?.firstCharge(fast, c)
                    Triple(c, turns, cHits)
                }
            val chargedHits = chargedOptions.flatMap { it.third }.toSet()
            val allHits = fastHits + chargedHits
            if (allHits.isEmpty()) return@mapNotNull null

            val chosenCharged = if (shields) {
                chargedOptions
                    .filter { it.second != null }
                    .minWithOrNull(
                        compareBy<Triple<MoveData, Int?, Set<Int>>> { it.second }
                            .thenByDescending { it.third.size }
                    ) ?: chargedOptions.maxByOrNull { it.third.size }
            } else {
                chargedOptions.maxWithOrNull(
                    compareBy<Triple<MoveData, Int?, Set<Int>>> { it.third.isNotEmpty() }
                        .thenBy { it.third.size }
                        .thenBy { -(it.second ?: 10000) }
                )
            }

            val myTypes = sp.parsedTypes()
            val defenseScore = if (myTypes.isEmpty()) 0 else {
                allHits.sumOf { idx -> -targets[idx].sumOf { atk -> tier(atk, myTypes) } }
            }

            val pick = RocketPick(
                mon = mon,
                species = sp,
                fast = fast,
                charged = chosenCharged?.first,
                turns = chosenCharged?.second,
                hits = allHits,
                fastHits = fastHits,
                chargedHits = chargedHits,
                chargedOnly = fastHits.isEmpty()
            )
            Candidate(pick, defenseScore)
        }.toMutableList()

        val team = mutableListOf<RocketPick>()
        val covered = mutableSetOf<Int>()
        while (team.size < 3 && candidates.isNotEmpty()) {
            val best = candidates.maxWith(
                compareBy<Candidate> { it.pick.hits.minus(covered).isNotEmpty() }
                    .thenBy { if (shields) it.pick.mon.cp >= SHIELD_VIABLE_CP else true }
                    .thenBy { !it.pick.chargedOnly }
                    .thenBy { it.pick.fastHits.minus(covered).size }
                    .thenBy { it.pick.hits.minus(covered).size }
                    .thenBy { if (shields) it.defenseScore else 0 }
                    .thenBy { if (shields) -(it.pick.turns ?: 10000) else 0 }
                    .thenBy { it.pick.hits.size }
                    .thenBy { it.pick.mon.cp }
            )
            team.add(best.pick)
            candidates.remove(best)
            covered.addAll(best.pick.hits)
        }
        return team
    }
}
