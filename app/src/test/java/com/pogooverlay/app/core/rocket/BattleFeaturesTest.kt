package com.pogooverlay.app.core.rocket

import com.pogooverlay.app.core.data.*
import com.pogooverlay.app.core.data.PokemonType.*
import com.pogooverlay.app.core.detector.*
import com.pogooverlay.app.core.pokebox.*
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class BattleFeaturesTest {
    companion object {
        private fun asset(name: String) = listOf(File("src/main/assets"), File("app/src/main/assets"))
            .first { it.isDirectory }.resolve("$name.json").readText()
        private val roster by lazy { BattleParsing.lineups(asset("rocket_lineups")) }
        private val species by lazy { BattleParsing.json.decodeFromString<List<PokemonSpecies>>(asset("pokemon_db")).associateBy { it.speciesId } }
        private val dex by lazy { RocketDex(species.values) }
        private val moves by lazy { BattleParsing.json.decodeFromString<List<MoveData>>(asset("moves_db")).associateBy { it.moveId } }
        private val trainer by lazy { BattleParsing.trainerMoves(asset("trainer_fast"), asset("trainer_charged")) }
        private val mon = SavedPokemon("a", "pikachu", "PIKACHU", cp = 900, ivAtk = 12, ivDef = 12, ivSta = 12,
            level = 25.0, fastMoveId = "THUNDER_SHOCK_FAST", chargedMove1Id = "THUNDERBOLT")
    }

    @Test fun everyClueAndLeaderHasAWorkingEnglishMatch() {
        RocketClue.entries.forEach { assertEquals(it.title, it, RocketClue.decode("Grunt: " + it.hint)) }
        assertEquals(RocketClue.WATER, RocketClue.decode("THESE WATERS\nARE TREACHEROUS!"))
        assertEquals(RocketClue.FAIRY, RocketClue.decode("Check out my cute Pokemon"))
        assertEquals(RocketClue.GROUND, RocketClue.decode("get ready to be defeated into the ground"))
        assertEquals(RocketClue.MIXED, RocketClue.decode("I've already won"))
        assertEquals(RocketClue.DECOY, RocketClue.decode("Giovanni? Fooled ya, twerp."))
        assertEquals(RocketClue.DRAGON, RocketClue.decode("Grunt Roaaaar"))
        assertEquals(RocketClue.WATER, RocketClue.decode("Team GO Rocket Grunt: ... treacherous!"))
        assertNull(RocketClue.decode("Grunt: shocked treacherous"))
    }

    @Test fun weakOrConflictingOcrNeverGuesses() {
        listOf("Battle", "Ready", "Get ready", "defeated", "Pokemon", "ke ke ke", "ROAR!", "Cute Pokémon fire breath")
            .forEach { assertNull(it, RocketClue.decode(it)) }
        assertEquals(2, RocketClue.WATER.profiles.size)
        assertEquals(2, RocketClue.MIXED.profiles.size)
    }

    @Test fun captureDoesNotCallRaidOrScanParsers() = runBlocking {
        val result = CapturePipelineRouter.dispatch<String, String>(OverlayMode.ROCKET,
            { error("raid") }, { error("scan") }, { RocketClue.decode("Fire breath") })
        assertEquals(CaptureRouteResult.Rocket(RocketClue.FIRE), result)
    }

    @Test fun allPositionsResolveAndRescueFlagsRemainSlotSpecific() {
        assertEquals(26, roster.size)
        assertEquals(78, roster.values.flatten().size)
        val names = roster.values.flatten().flatMap { it.pokemons }
        assertEquals(214, names.size)
        names.forEach { assertNotNull(it.name, dex.resolve(it.name)) }
        val dragon = roster.getValue(RocketClue.DRAGON.profiles.single())
        assertTrue(dragon.flatMap { it.pokemons }.any { it.name == "Garchomp" })
        assertFalse(dragon.filter { it.rescue }.flatMap { it.pokemons }.any { it.name == "Garchomp" })
    }

    private fun coverage(clue: RocketClue) = RocketAdvice.coverage(roster.getValue(clue.profiles.first())
        .flatMap { it.pokemons }.map { it.name to dex.resolve(it.name)!!.parsedTypes() })

    @Test fun dualTypesAndRepeatedPositionsCountCorrectly() {
        val water = coverage(RocketClue.WATER)
        assertEquals(ELECTRIC, water.first().type)
        assertEquals(8, water.first().hits)
        assertEquals(listOf("Swampert"), water.first().missed)
        assertEquals(GRASS, water[1].type)
        assertEquals(Coverage(ICE, 9, 6, emptyList()), coverage(RocketClue.DRAGON).first())
        assertEquals(-1, RocketAdvice.tier(ELECTRIC, listOf(WATER, GROUND)))
    }

    @Test fun invalidDataRejectedAndDownloadsDoNotRenewOldRevisions() {
        assertTrue(runCatching { BattleParsing.lineups("{}") }.isFailure)
        assertTrue(runCatching { BattleParsing.lineups(asset("rocket_lineups").replaceFirst("\"slot\":1", "\"slot\":3")) }.isFailure)
        assertTrue(runCatching { BattleParsing.trainerMoves("[]", "[]") }.isFailure)
        val later = Instant.parse("2027-02-01T00:00:00Z").toEpochMilli()
        val sources = BattleSources(roster, downloaded = later)
        assertTrue(sources.current(Instant.parse("2026-12-30T00:00:00Z").toEpochMilli()))
        assertFalse(sources.current(later))
        assertFalse(BattleSources().current(later))
    }

    @Test fun savedMovesAndTrainerEnergyOnly() {
        val targets = listOf(listOf(WATER))
        val unknown = mon.copy(fastMoveId = null)
        assertTrue(RocketAdvice.team(targets, listOf(unknown), species, moves, trainer, false).isEmpty())
        assertTrue(RaidBattleSimulator.simulatePersonalTeam(listOf(unknown), species, moves, species.getValue("swampert")).team.isEmpty())
        val picked = RocketAdvice.team(targets, listOf(mon), species, moves, trainer, true).single()
        val cost = -trainer.charged.getValue("thunderbolt").energy
        assertEquals(((cost + 8) / 9) * 2, picked.turns)
        assertNull(trainer.firstCharge(picked.fast.copy(type = "ice"), picked.charged!!))
        assertEquals(4, RocketClue.entries.count { it.usesShields })
    }

    @Test fun weatherSeparatesMoveAndCatchBoosts() {
        val raid = RaidBossEntry("Raikou", "5-Star", listOf("electric"), 1889, 1972, 2361, 2466)
        assertTrue(GameWeather.UNKNOWN.catchRange(raid).contains(" / "))
        assertEquals("Lv 25: 2361–2466", GameWeather.RAIN.catchRange(raid))
        assertEquals("Lv 20: 1889–1972", GameWeather.SUNNY.catchRange(raid))
        assertEquals(PokemonType.entries.toSet(), GameWeather.entries.flatMap { it.boosted }.toSet())
        fun dps(weather: GameWeather, attack: Double = 300.0) = RaidBattleSimulator.calculateCycleDps(attack, 100.0, emptyList(),
            moves.getValue("THUNDER_SHOCK_FAST"), moves.getValue("EARTHQUAKE"), emptyList(), false, weather.boosted)
        assertTrue(dps(GameWeather.SUNNY) > dps(GameWeather.UNKNOWN))
        assertTrue(dps(GameWeather.RAIN) > dps(GameWeather.UNKNOWN))
        // 4 x 1.2 rounds down to 4 at this lower attack breakpoint.
        assertEquals(dps(GameWeather.UNKNOWN, 200.0), dps(GameWeather.RAIN, 200.0), 0.00001)
        assertEquals(dps(GameWeather.UNKNOWN), dps(GameWeather.FOG), 0.00001)
    }

    @Test fun specialFormatsAreNotStandardTierFive() {
        listOf("5-Star Shadow Raid", "Super Mega Raid", "Gigantamax", "Dynamax", "Max Battle").forEach {
            assertFalse(it, BattleSettings.infer(it).standard)
        }
        assertEquals(6, BattleSettings.infer("6-Star Mega").tier)
        assertEquals(4, BattleSettings.infer("Mega").tier)
        assertEquals(5, BattleSettings.infer("Zygarde (10%)").tier)
        assertEquals(3, BattleSettings.infer("Tier 3").tier)
        assertEquals(1, megaMatches(species.getValue("charizard_mega_x"), listOf(FIRE, FLYING)))
    }

    @Test fun maxEligibilityIsIndividualAndCrownedIsAnException() {
        fun options(saved: SavedPokemon) = maxOptions(listOf(saved), species, moves, species.getValue("gyarados"))
        assertTrue(options(mon).isEmpty())
        assertEquals(ELECTRIC, options(mon.copy(maxForm = MaxForm.DYNAMAX, chargedMove1Id = "EARTHQUAKE")).single().attack)
        assertEquals(FIRE, options(mon.copy(maxForm = MaxForm.GIGANTAMAX, gMaxType = "fire")).single().attack)
        assertNull(options(mon.copy(maxForm = MaxForm.GIGANTAMAX)).single().attack)
        assertTrue(options(mon.copy(speciesId = "zacian_crowned_sword")).single().species.crowned())
        assertTrue(options(mon.copy(maxForm = MaxForm.DYNAMAX, isShadow = true)).isEmpty())
    }

    @Test fun oldBoxFormatDefaultsToUnknownAndNewFieldsRoundTrip() {
        val json = BattleParsing.json
        val old = json.decodeFromString<SavedPokemon>(json.encodeToString(mon))
        assertEquals(MaxForm.NONE, old.maxForm)
        val updated = old.copy(maxForm = MaxForm.GIGANTAMAX, gMaxType = "electric", hasGuard = true, hasSpirit = true)
        assertEquals(updated, json.decodeFromString<SavedPokemon>(json.encodeToString(updated)))
    }

    @Test fun leaderBareNamesRequireRocketContextAndPhrasesStillMatch() {
        listOf(
            "Cliff",
            "Meet me at Cliff PokéStop",
            "Arlo is my buddy",
            "Sierra Avenue Gym",
            "Giovanni's Pizza"
        ).forEach { assertNull(it, RocketClue.decode(it)) }

        assertEquals(RocketClue.CLIFF, RocketClue.decode("Team GO Rocket Leader Cliff"))
        assertEquals(RocketClue.ARLO, RocketClue.decode("Leader Arlo"))
        assertEquals(RocketClue.SIERRA, RocketClue.decode("Rocket Sierra"))
        assertEquals(RocketClue.GIOVANNI, RocketClue.decode("Team GO Rocket Boss Giovanni"))

        assertEquals(RocketClue.CLIFF, RocketClue.decode("My strength comes from my loyalty"))
        assertEquals(RocketClue.ARLO, RocketClue.decode("Learn your place in the world"))
        assertEquals(RocketClue.SIERRA, RocketClue.decode("I envy you"))
        assertEquals(RocketClue.GIOVANNI, RocketClue.decode("I will not tolerate your interference"))
        assertNull(RocketClue.decode("Team GO Rocket Leader Cliff vs Sierra"))
    }

    @Test fun decoyTakesPriorityOverAnyLeaderName() {
        assertEquals(RocketClue.DECOY, RocketClue.decode("Sierra? Fooled ya, twerp!"))
        assertEquals(RocketClue.DECOY, RocketClue.decode("Team GO Rocket Leader Cliff: Fooled ya, twerp"))
        assertEquals(RocketClue.DECOY, RocketClue.decode("Arlo: I envy you? Thought it was Giovanni"))
        assertEquals(RocketClue.DECOY, RocketClue.decode("Decoy Grunt"))
        assertNull(RocketClue.decode("Cute Pokémon decoy"))
    }

    @Test fun groundAndOcrToleranceAvoidMixedMisclassification() {
        listOf(
            "get ready to be defeated lnto the ground",
            "get ready to be defeated in to the ground",
            "get ready to be defeated 1nto the ground",
            "you'll be defeated into the gr0und"
        ).forEach { assertEquals(it, RocketClue.GROUND, RocketClue.decode(it)) }

        assertEquals(RocketClue.MIXED, RocketClue.decode("get ready to be defeated"))
        assertEquals(RocketClue.NORMAL, RocketClue.decode("Normal does'nt mean weak"))
        assertEquals(RocketClue.NORMAL, RocketClue.decode("Normal does nt mean weak"))
        assertEquals(RocketClue.NORMAL, RocketClue.decode("Normal doesn't mean weak"))
        assertEquals(RocketClue.NORMAL, RocketClue.decode("Normal doesnt mean weak"))
        assertEquals(RocketClue.GRASS, RocketClue.decode("Don't tang1e with us"))
        assertEquals(RocketClue.WATER, RocketClue.decode("These watars are treachcrous"))
        assertEquals(RocketClue.ICE, RocketClue.decode("Frozen in your"))
        assertEquals(RocketClue.DRAGON, RocketClue.decode("R0AR! How'd that sound?"))
        assertEquals(RocketClue.DRAGON, RocketClue.decode("Grunt: R0AR"))
        assertNull(RocketClue.decode("R0AR!"))
    }

    @Test fun searchMatchesLineupSpeciesAndLeaderTitle() {
        assertEquals(listOf(RocketClue.CLIFF), RocketClue.search("Cliff"))
        assertTrue(RocketClue.WATER in RocketClue.search("Swampert", roster))
        assertTrue(RocketClue.MIXED in RocketClue.search("Snorlax", roster))
        assertEquals(listOf(RocketClue.FIRE), RocketClue.search("fire breath"))
    }

    @Test fun shieldTeamRespectsCpViabilityChargedCoverageAndHiddenPowerFallback() {
        val targets = listOf(listOf(WATER))
        val tinyFast = mon.copy(id = "tiny", cp = 10, fastMoveId = "LOCK_ON_FAST", chargedMove1Id = "THUNDERBOLT")
        val solidFast = mon.copy(id = "solid", cp = 2500, fastMoveId = "THUNDER_SHOCK_FAST", chargedMove1Id = "THUNDERBOLT")
        val solidChargedOnly = mon.copy(
            id = "charged",
            speciesId = "mewtwo",
            cp = 3000,
            fastMoveId = "PSYCHO_CUT_FAST",
            chargedMove1Id = "THUNDERBOLT"
        )
        val picks = RocketAdvice.team(targets, listOf(tinyFast, solidChargedOnly, solidFast), species, moves, trainer, shields = true)
        assertEquals("solid", picks.first().mon.id)
        assertFalse(picks.first().chargedOnly)
        assertEquals("charged", picks[1].mon.id)
        assertTrue(picks[1].chargedOnly)
        assertEquals("tiny", picks[2].mon.id)

        val hpFast = moves.getValue("HIDDEN_POWER_FIGHTING_FAST")
        val tb = moves.getValue("THUNDERBOLT")
        val hpTurns = trainer.firstCharge(hpFast, tb)
        assertNotNull(hpTurns)
        assertTrue(hpTurns!! > 0)

        val brokenTrainer = TrainerMoves(
            fast = mapOf("hiddenpower" to TrainerMove("Hidden Power", "Normal", energy = 0, turns = 3)),
            charged = trainer.charged
        )
        assertNull(brokenTrainer.firstCharge(hpFast, tb))
    }

    @Test fun partialUnresolvedSpeciesPreservesResolvedCoverage() {
        assertNotNull(dex.resolve("Nidoran♀"))
        assertNotNull(dex.resolve("Alolan Vulpix"))
        assertNotNull(dex.resolve("Vulpix (Alolan)"))
        val slots = listOf(
            RocketSlot(1, listOf(Opponent("Swampert"), Opponent("FutureMon XYZ")), rescue = true)
        )
        val result = dex.resolveTargets(slots)
        assertEquals(listOf("Swampert"), result.resolved.map { it.first })
        assertEquals(listOf("FutureMon XYZ"), result.unresolved)
        assertTrue(result.hasAny)
        assertFalse(result.complete)
        val plan = RocketAdvice.coverage(result.resolved)
        assertEquals(GRASS, plan.first().type)
        assertEquals(1, plan.first().hits)
    }

    @Test fun battleSourcesAllowsNegativeClockSkewAndGuardsMalformedTimestamp() {
        val basis = Instant.parse("2026-12-27T00:00:00Z").toEpochMilli()
        val sources = BattleSources(roster)
        assertTrue(sources.current(basis - 3_600_000L))
        assertFalse(sources.current(basis - 2 * 86_400_000L))
        val malformed = BattleSources(roster, revision = "not-a-timestamp")
        assertFalse(malformed.current(basis))
    }

    @Test fun pokemonRepositoryFiltersMalformedEntriesAndReadsLegacyCache() {
        val raw = """
            [
              {"name":"Raikou","tier":"5-Star","types":[{"name":"Electric"}],"combatPower":{"normal":{"min":1889,"max":1972},"boosted":{"min":2361,"max":2466}}},
              {"name":"NoTypes","tier":"3-Star","types":[]},
              {"name":"NoTier","tier":"","types":[{"name":"Fire"}]},
              {"name":"BadCp","tier":"3-Star","types":[{"name":"Water"}],"combatPower":{"normal":{"min":2000,"max":1000}}},
              {"name":"ZeroCp","tier":"1-Star","types":[{"name":"Grass"}],"combatPower":{"normal":{"min":0,"max":500}}},
              {"name":"BadBoost","tier":"5-Star","types":[{"name":"Ice"}],"combatPower":{"normal":{"min":1000,"max":1100},"boosted":{"min":1600,"max":1500}}}
            ]
        """.trimIndent()
        val parsed = PokemonRepository.parseValidRaids(raw)
        assertEquals(listOf("Raikou"), parsed.map { it.name })
        assertTrue(PokemonRepository.parseValidRaids("""[{"name":"Bad","tier":"","types":[]}]""").isEmpty())

        val (legacyJson, legacyTs) = PokemonRepository.unpackRaidsCache(raw, 12345L)
        assertEquals(raw, legacyJson)
        assertEquals(12345L, legacyTs)

        val wrapped = """{"fetchedAtEpochMs":99999,"raidsJson":"[]"}"""
        val (envJson, envTs) = PokemonRepository.unpackRaidsCache(wrapped, 12345L)
        assertEquals("[]", envJson)
        assertEquals(99999L, envTs)
    }
}
