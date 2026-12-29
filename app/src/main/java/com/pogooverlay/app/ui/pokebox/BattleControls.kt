package com.pogooverlay.app.ui.pokebox

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pogooverlay.app.core.data.*
import com.pogooverlay.app.core.pokebox.*
import com.pogooverlay.app.ui.theme.*

private const val MEGA_PREFS_NAME = "pokebox_mega_prefs"
private const val KEY_READY_MEGAS = "ready_mega_levels"
private const val T5_ENRAGE_GEMS = 8

private enum class MegaLevel(val label: String, val shortLabel: String) {
    BASE("Base", "Base"),
    HIGH("High", "High"),
    MAX("Max", "Max"),
    SUPER_MAX("Super Max", "Super Max");

    companion object {
        fun fromStored(raw: String?): MegaLevel =
            entries.firstOrNull { it.name == raw } ?: BASE
    }
}

private fun loadReadyMegas(prefs: SharedPreferences): Map<String, MegaLevel> {
    val raw = prefs.getString(KEY_READY_MEGAS, null).orEmpty()
    if (raw.isBlank()) return emptyMap()
    return raw.split(",")
        .mapNotNull { entry ->
            val id = entry.substringBefore(":").trim()
            if (id.isEmpty()) return@mapNotNull null
            val levelName = entry.substringAfter(":", "").trim()
            id to MegaLevel.fromStored(levelName)
        }
        .toMap()
}

private fun saveReadyMegas(prefs: SharedPreferences, entries: Map<String, MegaLevel>) {
    val encoded = entries.entries.joinToString(",") { (id, level) -> "$id:${level.name}" }
    prefs.edit().putString(KEY_READY_MEGAS, encoded).apply()
}

@Composable
private fun Hint(text: String) {
    Text(text, color = PokedexMuted, fontSize = 12.sp, lineHeight = 17.sp)
}

@Composable
internal fun <T> Choice(title: String, value: T, options: List<T>, label: (T) -> String, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Surface(
            color = PokedexSubtle,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().clickable { open = true }
        ) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = PokedexMuted, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                Text(label(value), color = PokedexInk, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text(if (open) "▴" else "▾", color = PokedexInk)
            }
        }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            modifier = Modifier.heightIn(max = 280.dp)
        ) {
            options.forEach { option ->
                val isSelected = option == value
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label(option),
                            color = PokedexInk,
                            fontSize = 14.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                        )
                    },
                    onClick = {
                        pick(option)
                        open = false
                    }
                )
            }
        }
    }
}

@Composable
internal fun BattleControls(settings: BattleSettings, update: (BattleSettings) -> Unit, boss: PokemonSpecies,
                            saved: List<SavedPokemon>, dex: Map<String, PokemonSpecies>,
                            moves: Map<String, MoveData>, raid: RaidBossEntry? = null) {
    Choice("Battle", settings.format, Format.entries, { it.label }) { update(settings.copy(format = it)) }
    key(boss.speciesId, settings.format) {
        when (settings.format) {
            Format.RAID -> {
                Choice("Tier", settings.tier, listOf(1, 3, 4, 5, 6), { if (it == 4) "T4 / Mega" else "T$it" }) {
                    update(settings.copy(tier = it))
                }
                Choice("Weather", settings.weather, GameWeather.entries, { it.label }) {
                    update(settings.copy(weather = it))
                }
                if (settings.weather != GameWeather.UNKNOWN)
                    Hint("Boosted attacks: " + settings.weather.boosted.joinToString { it.displayName })
                if (raid != null && BattleSettings.infer(raid.tier + " " + raid.name).format == Format.RAID &&
                    settings.tier == BattleSettings.infer(raid.tier).tier) {
                    val range = settings.weather.catchRange(raid, isShadow = false)
                    if (range.isNotEmpty()) Hint("Catch CP • $range (IV floor 10/10/10+)")
                }
            }
            Format.SHADOW -> {
                var gems by remember { mutableStateOf(0) }
                var groupGems by remember { mutableStateOf(0) }
                Choice("Weather", settings.weather, GameWeather.entries, { it.label }) {
                    update(settings.copy(weather = it))
                }
                if (raid != null && BattleSettings.infer(raid.tier + " " + raid.name).format == Format.SHADOW) {
                    val range = settings.weather.catchRange(raid, isShadow = true)
                    if (range.isNotEmpty()) Hint("Catch CP • $range")
                }
                Choice("Purified Gems ready", gems, (0..5).toList(), { it.toString() }) { gems = it }
                Choice("Group Gems total (opt)", groupGems, (0..12).toList(), { if (it == 0) "Not set" else "$it" }) {
                    groupGems = it
                }
                val totalGems = maxOf(gems, groupGems)
                Hint(when {
                    gems == 0 && groupGems == 0 ->
                        "No Gems selected. ~$T5_ENRAGE_GEMS group Gems subdue a T5 enrage."
                    groupGems > 0 && totalGems < T5_ENRAGE_GEMS ->
                        "$gems/5 yours • $totalGems/$T5_ENRAGE_GEMS group Gems (${T5_ENRAGE_GEMS - totalGems} more needed for ~T5 enrage)."
                    groupGems > 0 ->
                        "$gems/5 yours • $totalGems group Gems ready (meets ~$T5_ENRAGE_GEMS to subdue T5 enrage)."
                    else ->
                        "$gems of 5 usable. Coordinate with your group (~$T5_ENRAGE_GEMS total subdue a T5 enrage)."
                })
                Hint("4 Shadow Shards make 1 Gem. Enrage isn’t included in ordinary raid estimates.")
                AttackTypes(boss)
            }
            Format.SUPER -> {
                var shields by remember { mutableStateOf(0) }
                var ready by remember { mutableStateOf(0) }
                Choice("Boss shields", shields, (0..20).toList(), { if (it == 0) "Unknown" else "$it" }) { shields = it }
                Choice("Trainers with a Mega", ready, (0..20).toList(), { "$it" }) { ready = it }
                Hint(when {
                    shields == 0 -> "Check the shield count. Each Trainer can break one with a Mega Charged Attack."
                    ready < shields -> "Need ${shields - ready} more Mega-equipped Trainers to cover all shields."
                    else -> "Enough shield breakers if each uses a Mega Charged Attack. Damage still matters."
                })
                Hint("Primal forms don’t count. No Mega? Wait for the lobby timer instead of tapping Ready.")
                AttackTypes(boss)
            }
            Format.MAX -> {
                val candidates = remember(saved, dex, moves, boss) { maxOptions(saved, dex, moves, boss) }
                val candidateIds = remember(candidates) { candidates.mapTo(mutableSetOf()) { it.saved.id } }
                var party by remember(boss.speciesId) { mutableStateOf(emptySet<String>()) }
                val activeParty = remember(party, candidateIds) { party.intersect(candidateIds) }
                LaunchedEffect(candidateIds) {
                    if (party != activeParty) party = activeParty
                }
                val members = candidates.filter { it.saved.id in activeParty }
                Hint("Max party ${activeParty.size}/3 • Choose up to three. Set eligibility and unlocked moves in Pokébox.")
                if (members.isNotEmpty()) Hint(listOfNotNull(
                    if (members.any { it.tier > 0 }) "Strong attack" else null,
                    if (members.any { it.saved.hasGuard }) "Guard" else null,
                    if (members.any { it.saved.hasSpirit }) "Spirit" else null
                ).joinToString(" • ").ifEmpty { "No confirmed strong attack or support move" })
                candidates.forEach { member ->
                    val mon = member.saved
                    val selected = mon.id in activeParty
                    val attack = when {
                        member.species.crowned() && member.attack != null -> {
                            val moveName = member.species.crownedMaxAttackName() ?: "Signature"
                            val eff = when {
                                member.tier > 0 -> "strong"
                                member.tier < 0 -> "resisted"
                                else -> "neutral"
                            }
                            "Crowned · $moveName (${member.attack.displayName}) • $eff"
                        }
                        member.attack == null -> "Attack type unknown"
                        else -> member.attack.displayName + if (member.tier > 0) " • strong" else if (member.tier < 0) " • resisted" else " • neutral"
                    }
                    Row(Modifier.fillMaxWidth().clickable(enabled = selected || activeParty.size < 3) {
                        party = if (selected) activeParty - mon.id else activeParty + mon.id
                    }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(selected, onCheckedChange = null, enabled = selected || activeParty.size < 3)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(member.species.speciesName + " · CP " + mon.cp, color = PokedexInk, fontSize = 13.sp)
                            Hint(attack + (if (mon.hasGuard) " • Guard" else "") + (if (mon.hasSpirit) " • Spirit" else ""))
                        }
                    }
                }
                Hint("Dynamax uses the Fast Attack type. G-Max uses its own move. Crowned forms use Behemoth Blade/Bash (Steel). Guard protects; Spirit heals.")
                AttackTypes(boss)
            }
        }
    }
}

@Composable
private fun AttackTypes(boss: PokemonSpecies) {
    Hint("Target weaknesses: " + TypeEffectivenessChart.calculate(boss.parsedTypes())
        .orderedWeaknesses.joinToString { it.attackType.displayName })
}

@Composable
internal fun MegaPicker(boss: PokemonSpecies, dex: Map<String, PokemonSpecies>, team: List<PersonalCounterResult>) {
    var show by remember(boss) { mutableStateOf(false) }
    TextButton(onClick = { show = !show }) { Text(if (show) "Hide Mega options" else "Compare ready Megas") }
    if (!show) return

    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(MEGA_PREFS_NAME, Context.MODE_PRIVATE) }
    var candy by remember { mutableStateOf(true) }
    val megas = remember(dex) { dex.values.filter { it.isMegaOrPrimal() }.sortedBy { it.speciesName } }
    var readyMap by remember(prefs) { mutableStateOf(loadReadyMegas(prefs)) }
    val ready = remember(readyMap, dex) { readyMap.keys.mapNotNull { dex[it] } }

    val catchTypes = dex[boss.speciesId.substringBefore("_mega").substringBefore("_primal")]?.parsedTypes() ?: boss.parsedTypes()
    val targets = if (candy) catchTypes else team.flatMap { listOfNotNull(it.fastMove, it.chargedMove) }
        .mapNotNull { PokemonType.fromApiKey(it.type) }

    Choice("Goal", candy, listOf(true, false), { if (it) "Catch Candy" else "Team Damage" }) { candy = it }
    Choice<PokemonSpecies?>("Ready now", null, megas.filterNot { it in ready },
        { it?.speciesName ?: "Add a Mega or Primal" }) { picked ->
        if (picked != null) {
            val next = readyMap + (picked.speciesId to MegaLevel.BASE)
            readyMap = next
            saveReadyMegas(prefs, next)
        }
    }
    Hint(when {
        candy -> "Catch Candy bonus for shared types: " + catchTypes.joinToString { it.displayName } +
            ". Primal Reversion passively boosts its weather-trio types."
        targets.isEmpty() -> "Add saved moves in Pokébox to compare team damage boosts."
        else -> "Damage boost vs your recommended moves. Primal boosts apply from any party slot; Mega boosts require active slot and don’t stack."
    })
    ready.sortedByDescending { megaMatches(it, targets) }.forEach { mega ->
        val matches = megaMatches(mega, targets)
        val level = readyMap[mega.speciesId] ?: MegaLevel.BASE
        val result = when {
            candy -> if (matches > 0) "Candy match" else "No candy match"
            targets.isEmpty() -> "No team moves yet"
            else -> "$matches/${targets.size} moves boosted"
        }
        val tag = if (mega.isPrimal()) {
            "Primal passive boost • not for Super Mega shields"
        } else {
            "Mega Lv: ${level.shortLabel} • Super Mega shield-eligible"
        }
        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(mega.speciesName + " · " + result, color = PokedexInk, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    Hint(tag)
                }
                TextButton(onClick = {
                    val next = readyMap - mega.speciesId
                    readyMap = next
                    saveReadyMegas(prefs, next)
                }) { Text("Remove") }
            }
            Choice("Mega Level", level, MegaLevel.entries, { it.label }) { picked ->
                val next = readyMap + (mega.speciesId to picked)
                readyMap = next
                saveReadyMegas(prefs, next)
            }
        }
    }
}
