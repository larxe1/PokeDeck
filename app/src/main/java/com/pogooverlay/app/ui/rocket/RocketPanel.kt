package com.pogooverlay.app.ui.rocket

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pogooverlay.app.PoGoOverlayApp
import com.pogooverlay.app.core.data.*
import com.pogooverlay.app.core.pokebox.*
import com.pogooverlay.app.core.rocket.*
import com.pogooverlay.app.ui.components.TypeChip
import com.pogooverlay.app.ui.components.TypeDot
import com.pogooverlay.app.ui.theme.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
private fun Note(text: String, warning: Boolean = false) {
    Text(text, color = if (warning) PokedexDanger else PokedexMuted, fontSize = 13.sp, lineHeight = 18.sp)
}

@Composable
private fun Title(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, fontWeight = FontWeight.Bold, color = PokedexInk, fontSize = 16.sp)
}

private fun date(value: Long?) = value?.let {
    Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm"))
} ?: "offline copy"

private fun profileLabel(profile: String): String = when {
    "Female" in profile -> "Female"
    "Male" in profile -> "Male"
    else -> profile
}

private fun profilePreview(lineup: List<RocketSlot>?): String? {
    val names = lineup.orEmpty()
        .sortedBy { it.slot }
        .flatMap { it.pokemons }
        .map { it.name.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    if (names.isEmpty()) return null
    return names.take(2).joinToString(" & ")
}

@Composable
fun RocketPanel(
    initial: RocketClue? = null,
    onClose: (() -> Unit)? = null,
    missed: Boolean = false,
    onStopOverlay: (() -> Unit)? = null
) {
    val app = PoGoOverlayApp.instance
    val scope = rememberCoroutineScope()
    val data by app.battles.sources.collectAsState()
    val species by app.repository.species.collectAsState()
    val box by app.pokeboxRepository.savedPokemon.collectAsState()
    val moves by app.pokeboxRepository.movesById.collectAsState()
    val dex = remember(species) { RocketDex(species) }
    val ids = remember(species) { species.associateBy { it.speciesId } }
    var selection by remember(initial) { mutableStateOf(initial) }
    var search by remember { mutableStateOf("") }
    var showSources by remember { mutableStateOf(false) }
    val now by produceState(System.currentTimeMillis(), data) {
        while (true) { value = System.currentTimeMillis(); delay(60000) }
    }
    val fresh = data.current(now)
    val clue = selection
    // Keep chosen variant and scroll position across Sources toggles.
    var chosen by remember(clue, data.revision) { mutableStateOf<String?>(null) }

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (clue == null) {
                Title("Team GO Rocket", Modifier.weight(1f))
            } else {
                TextButton(
                    onClick = { selection = null; search = "" },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) { Text("All clues") }
                Spacer(Modifier.weight(1f))
            }
            TextButton(
                onClick = { showSources = !showSources },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) { Text(if (showSources) "Hide data" else "Sources") }
            if (onStopOverlay != null) {
                TextButton(
                    onClick = onStopOverlay,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = PokedexDanger)
                ) { Text("Stop") }
            }
            if (onClose != null) {
                TextButton(
                    onClick = onClose,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) { Text("Close") }
            }
        }
        key(clue) {
            Column(
                Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                if (showSources) {
                    Title("Battle data")
                    Note("Lineups: Leek Duck via pokelitee/leak-duck • revision " + data.revision.take(10))
                    if (data.revision == BUNDLE_REV) Note("Bundled snapshot • compared 27 Dec 2026")
                    Note("Lineups fetched: " + date(data.downloaded))
                    Note("Trainer moves (PoGoAPI): " + when {
                        data.trainer == null -> "unavailable"
                        data.movesDownloaded == null -> "bundled snapshot (27 Dec 2026)"
                        else -> date(data.movesDownloaded)
                    })
                    Note("Raids use ScrapedDuck / Leek Duck. Refresh raids on the Raids tab.")
                    Note("Exact lineups hide 30 days after comparison or a new revision. Downloading the same file won’t reset that window.")
                    OutlinedButton(
                        onClick = { scope.launch { app.battles.refresh(force = true) } },
                        enabled = !data.refreshing
                    ) {
                        Text(if (data.refreshing) "Checking…" else "Refresh lineups and moves")
                    }
                    data.message?.let { Note(it) }
                    HorizontalDivider(color = PokedexBorder)
                }
                if (!fresh && !data.refreshing) Note("Lineup unverified. Showing general type advice only.", true)
                if (clue == null) {
                    if (missed && search.isBlank()) Note("No clear clue. Choose a line or trainer.")
                    OutlinedTextField(
                        search, { search = it.take(160) }, Modifier.fillMaxWidth(),
                        label = { Text("Dialogue, type, trainer or Pokémon") }, singleLine = true,
                        shape = RoundedCornerShape(16.dp)
                    )
                    val results = remember(search, data.lineups) { RocketClue.search(search, data.lineups) }
                    if (results.isEmpty()) Note("Try a shorter phrase, like “fire breath” or a Pokémon name.")
                    results.forEach { entry ->
                        Row(
                            Modifier.fillMaxWidth().clickable { selection = entry; showSources = false }
                                .padding(vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            entry.type?.let { TypeDot(it, size = 30.dp) } ?: Surface(
                                color = PokedexSubtle, shape = RoundedCornerShape(50)
                            ) { Text("R", color = PokedexDanger, fontWeight = FontWeight.Black, modifier = Modifier.padding(9.dp)) }
                            Column(Modifier.weight(1f)) { Title(entry.title); Note(entry.hint) }
                            Text("›", color = PokedexMuted, fontSize = 21.sp)
                        }
                        HorizontalDivider(color = PokedexBorder)
                    }
                } else {
                    Title(if (clue.usesShields) clue.title else clue.title + " Grunt")
                    Note(clue.hint)
                    val profiles = clue.profiles
                    val available = if (fresh) data.lineups else emptyMap()
                    if (profiles.size > 1 && fresh) {
                        Note("Same clue, two teams. Choose the Grunt if known.")
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            (listOf<String?>(null) + profiles).forEach { option ->
                                val label = if (option == null) {
                                    "Both"
                                } else {
                                    val preview = profilePreview(available[option])
                                    if (preview != null) "${profileLabel(option)} · $preview" else profileLabel(option)
                                }
                                FilterChip(chosen == option, { chosen = option }, label = { Text(label) })
                            }
                        }
                    }
                    val selected = profiles.filter { chosen == null || it == chosen }
                    val slots = selected.flatMap { available[it].orEmpty() }
                    val resolvedTargets = remember(slots, dex) { dex.resolveTargets(slots) }
                    val exact = resolvedTargets.hasAny
                    val defenders = if (exact) {
                        resolvedTargets.resolved
                    } else {
                        listOfNotNull(clue.type?.let { clue.title to listOf(it) })
                    }
                    val coverage = remember(defenders) { RocketAdvice.coverage(defenders) }
                    if (resolvedTargets.unresolved.isNotEmpty()) {
                        val total = resolvedTargets.resolved.size + resolvedTargets.unresolved.size
                        Note(
                            "Unrecognized in local Pokédex: ${resolvedTargets.unresolved.joinToString()}. " +
                                if (exact) "Coverage uses ${resolvedTargets.resolved.size}/$total resolved options."
                                else "Showing general type advice.",
                            warning = true
                        )
                    }
                    if (exact) {
                        if (selected.size > 1 && fresh) {
                            selected.forEach { profile ->
                                key(profile) {
                                    val profileSlots = available[profile].orEmpty()
                                    val pRes = remember(profileSlots, dex) { dex.resolveTargets(profileSlots) }
                                    val pBest = remember(pRes.resolved) { RocketAdvice.coverage(pRes.resolved).firstOrNull() }
                                    if (pBest != null) {
                                        val suffix = if (pRes.unresolved.isNotEmpty()) " (${pRes.unresolved.size} unmapped)" else ""
                                        Note("${profileLabel(profile)}: ${pBest.type.displayName} hits ${pBest.hits}/${pRes.resolved.size}$suffix")
                                    }
                                }
                            }
                        }
                        coverage.forEachIndexed { index, attack ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TypeChip(attack.type, compact = true)
                                Note(
                                    if (index == 0) {
                                        "Strong against ${attack.hits}/${resolvedTargets.resolved.size} " +
                                            if (selected.size > 1) "combined slot options" else "slot options"
                                    } else {
                                        "Backup for ${attack.hits} more"
                                    }
                                )
                            }
                            if (index == 0 && attack.missed.isNotEmpty()) Note("Misses: " + attack.missed.distinct().joinToString())
                        }
                    } else if (clue.type != null) {
                        Note(
                            "Against pure " + clue.title + ": " + TypeEffectivenessChart.calculate(listOfNotNull(clue.type))
                                .orderedWeaknesses.joinToString { it.attackType.displayName }
                        )
                    } else {
                        Note("Check each opponent’s types before picking a team.")
                    }
                    Note(if (clue.usesShields) "Expect two shields. Use quick Charged Attacks first." else "Grunts don’t use shields.")
                    val team = remember(defenders, box, ids, moves, data.trainer, clue) {
                        RocketAdvice.team(defenders.map { it.second }, box, ids, moves, data.trainer, clue.usesShields)
                    }
                    if (defenders.isNotEmpty()) {
                        HorizontalDivider(color = PokedexBorder)
                        Title("Your best counters")
                        if (clue.usesShields && data.trainer == null) {
                            Note("Trainer move timing unavailable. Ranking by type and CP.")
                        }
                        if (team.isEmpty()) Note("No matching Fast or Charged Attacks saved. Check moves in Pokébox.")
                        team.forEach { p ->
                            val tag = if (p.chargedOnly) " · charged SE" else ""
                            Text(
                                p.species.speciesName + " · CP " + p.mon.cp + " · " + p.fast.displayName + tag,
                                color = PokedexInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                            )
                            val charged = p.charged
                            val turns = p.turns
                            if (clue.usesShields && charged != null && turns != null) {
                                Note("${charged.displayName} in $turns turns from zero energy")
                            } else if (p.chargedOnly && charged != null) {
                                val turnText = if (turns != null) " ($turns turns)" else ""
                                Note("SE Charged Attack: ${charged.displayName}$turnText")
                            }
                        }
                    }
                    selected.forEach { profile ->
                        available[profile]?.let { lineup ->
                            HorizontalDivider(color = PokedexBorder)
                            Title(if (clue.usesShields) "Possible lineup" else profile)
                            lineup.forEach { slot ->
                                val names = slot.pokemons.joinToString { it.name }
                                Text(slot.slot.toString() + "   " + names, fontSize = 14.sp, color = PokedexInk)
                            }
                            Note("Possible rescue: " + lineup.filter { it.rescue }.flatMap { it.pokemons }.distinct().joinToString { it.name })
                        }
                    }
                    if (fresh) Note("Leek Duck • " + data.revision.take(10) + " • Options, not odds.")
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}
