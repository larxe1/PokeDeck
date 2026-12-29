package com.pogooverlay.app.core.pokebox

import com.pogooverlay.app.core.data.PokemonSpecies
import com.pogooverlay.app.core.data.PokemonType.*
import com.pogooverlay.app.core.data.RaidBossEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BattleRulesTest {
    companion object {
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
        }

        private fun asset(name: String): String =
            listOf(File("src/main/assets"), File("app/src/main/assets"))
                .first { it.isDirectory }
                .resolve("$name.json")
                .readText()

        private val species by lazy {
            json.decodeFromString<List<PokemonSpecies>>(asset("pokemon_db")).associateBy { it.speciesId }
        }

        private val moves by lazy {
            json.decodeFromString<List<MoveData>>(asset("moves_db")).associateBy { it.moveId }
        }
    }

    @Test
    fun meganiumAndYanmegaAreNotMisclassifiedAsMegaTierFour() {
        val meganium = BattleSettings.infer("Meganium")
        val yanmega = BattleSettings.infer("Yanmega")
        assertEquals(Format.RAID, meganium.format)
        assertEquals(5, meganium.tier)
        assertEquals(Format.RAID, yanmega.format)
        assertEquals(5, yanmega.tier)

        val megaGengar = BattleSettings.infer("Mega Gengar")
        assertEquals(Format.RAID, megaGengar.format)
        assertEquals(4, megaGengar.tier)

        val megaCharizardX = BattleSettings.infer("Charizard (Mega X)")
        assertEquals(Format.RAID, megaCharizardX.format)
        assertEquals(4, megaCharizardX.tier)

        val megaLegendary = BattleSettings.infer("6-Star Mega")
        assertEquals(Format.RAID, megaLegendary.format)
        assertEquals(6, megaLegendary.tier)

        val superMega = BattleSettings.infer("Super Mega Raid")
        assertEquals(Format.SUPER, superMega.format)
        assertEquals(4, superMega.tier)
    }

    @Test
    fun shadowCatchRangeIncludesIvFloorAndNullBoostedFallsBackGracefully() {
        val shadowRaid = RaidBossEntry("Shadow Larvitar", "1-Star Shadow", listOf("rock", "ground"), 513, 594, 642, 743)
        assertEquals("Lv 25: 642–743 (IV floor 6/6/6+)", GameWeather.PARTLY.catchRange(shadowRaid, isShadow = true))
        assertEquals("Lv 20: 513–594 (IV floor 6/6/6+)", GameWeather.RAIN.catchRange(shadowRaid, isShadow = true))
        assertEquals(
            "Lv 20: 513–594 / Lv 25: 642–743 (IV floor 6/6/6+)",
            GameWeather.UNKNOWN.catchRange(shadowRaid, isShadow = true)
        )

        val missingBoost = RaidBossEntry("Raikou", "5-Star", listOf("electric"), 1889, 1972, null, null)
        val fallback = GameWeather.RAIN.catchRange(missingBoost, isShadow = false)
        assertTrue(fallback.contains("Lv 20: 1889–1972"))
        assertTrue(fallback.contains("weather-boosted"))
        assertFalse(fallback.isBlank())

        val shadowMissingBoost = GameWeather.RAIN.catchRange(missingBoost, isShadow = true)
        assertTrue(shadowMissingBoost.contains("Lv 20: 1889–1972"))
        assertTrue(shadowMissingBoost.contains("6/6/6+"))
    }

    @Test
    fun crownedZacianAndZamazentaUseSteelSignatureMaxAttack() {
        val zacian = SavedPokemon(
            id = "z1",
            speciesId = "zacian_crowned_sword",
            pokebattlerId = "ZACIAN_CROWNED_SWORD",
            cp = 4000,
            ivAtk = 15,
            ivDef = 15,
            ivSta = 15,
            level = 40.0
        )
        val zamazenta = SavedPokemon(
            id = "z2",
            speciesId = "zamazenta_crowned_shield",
            pokebattlerId = "ZAMAZENTA_CROWNED_SHIELD",
            cp = 3900,
            ivAtk = 15,
            ivDef = 15,
            ivSta = 15,
            level = 40.0
        )

        val vsIce = maxOptions(listOf(zacian, zamazenta), species, moves, species.getValue("glaceon"))
        assertEquals(2, vsIce.size)
        vsIce.forEach { member ->
            assertEquals(STEEL, member.attack)
            assertEquals(1, member.tier)
        }

        val vsRockIce = maxOptions(listOf(zacian), species, moves, species.getValue("aurorus")).single()
        assertEquals(STEEL, vsRockIce.attack)
        assertEquals(2, vsRockIce.tier)

        val vsFire = maxOptions(listOf(zamazenta), species, moves, species.getValue("flareon")).single()
        assertEquals(STEEL, vsFire.attack)
        assertEquals(-1, vsFire.tier)

        assertEquals("Behemoth Blade", species.getValue("zacian_crowned_sword").crownedMaxAttackName())
        assertEquals("Behemoth Bash", species.getValue("zamazenta_crowned_shield").crownedMaxAttackName())
    }

    @Test
    fun primalFormsIncludedInIsMegaOrPrimalAndMegaMatches() {
        val kyogrePrimal = species.getValue("kyogre_primal")
        val groudonPrimal = species.getValue("groudon_primal")
        val charizardMegaX = species.getValue("charizard_mega_x")
        val meganium = species.getValue("meganium")
        val yanmega = species.getValue("yanmega")

        assertTrue(kyogrePrimal.isMegaOrPrimal())
        assertTrue(kyogrePrimal.isPrimal())
        assertTrue(groudonPrimal.isMegaOrPrimal())
        assertTrue(groudonPrimal.isPrimal())
        assertTrue(charizardMegaX.isMegaOrPrimal())
        assertFalse(charizardMegaX.isPrimal())
        assertFalse(meganium.isMegaOrPrimal())
        assertFalse(yanmega.isMegaOrPrimal())

        // Primal Kyogre passively boosts Water, Electric, Bug; Primal Groudon boosts Fire, Grass, Ground.
        assertEquals(3, megaMatches(kyogrePrimal, listOf(WATER, ELECTRIC, BUG)))
        assertEquals(0, megaMatches(kyogrePrimal, listOf(FIRE, GROUND)))
        assertEquals(3, megaMatches(groudonPrimal, listOf(FIRE, GRASS, GROUND)))
        assertEquals(1, megaMatches(charizardMegaX, listOf(FIRE, FLYING)))
    }

    @Test
    fun simulatorAppliesWeatherIndependentlyAndPicksBestSecondChargedMove() {
        val fastElectric = moves.getValue("THUNDER_SHOCK_FAST")
        val chargedGround = moves.getValue("EARTHQUAKE")
        val chargedElectric = moves.getValue("THUNDERBOLT")

        // Only fast boosted in Rain, only charged boosted in Sunny.
        val baseDps = RaidBattleSimulator.calculateCycleDps(
            300.0, 120.0, emptyList(), fastElectric, chargedGround, emptyList(), false, emptySet()
        )
        val fastOnlyDps = RaidBattleSimulator.calculateCycleDps(
            300.0, 120.0, emptyList(), fastElectric, chargedGround, emptyList(), false, GameWeather.RAIN.boosted
        )
        val chargedOnlyDps = RaidBattleSimulator.calculateCycleDps(
            300.0, 120.0, emptyList(), fastElectric, chargedGround, emptyList(), false, GameWeather.SUNNY.boosted
        )
        val bothDps = RaidBattleSimulator.calculateCycleDps(
            300.0, 120.0, emptyList(), fastElectric, chargedGround, emptyList(), false,
            GameWeather.RAIN.boosted + GameWeather.SUNNY.boosted
        )
        assertTrue(fastOnlyDps > baseDps)
        assertTrue(chargedOnlyDps > baseDps)
        assertTrue(bothDps > fastOnlyDps)
        assertTrue(bothDps > chargedOnlyDps)

        // Second charged move picked when stronger vs boss.
        val dualMoveMon = SavedPokemon(
            id = "m1",
            speciesId = "pikachu",
            pokebattlerId = "PIKACHU",
            cp = 1000,
            ivAtk = 15,
            ivDef = 15,
            ivSta = 15,
            level = 30.0,
            fastMoveId = fastElectric.moveId,
            chargedMove1Id = chargedGround.moveId,
            chargedMove2Id = chargedElectric.moveId
        )
        val vsGyarados = RaidBattleSimulator.simulatePersonalTeam(
            listOf(dualMoveMon), species, moves, species.getValue("gyarados")
        )
        assertEquals(chargedElectric.moveId, vsGyarados.team.single().chargedMove?.moveId)

        // Missing fast move is never silently replaced.
        val incomplete = dualMoveMon.copy(id = "m2", fastMoveId = null)
        val emptyVerdict = RaidBattleSimulator.simulatePersonalTeam(
            listOf(incomplete), species, moves, species.getValue("gyarados")
        )
        assertTrue(emptyVerdict.team.isEmpty())
    }

    @Test
    fun legacySavedPokemonJsonDeserializesWithDefaults() {
        val legacyJson = """
            {
              "id": "legacy-1",
              "speciesId": "machamp",
              "pokebattlerId": "MACHAMP",
              "cp": 3056,
              "ivAtk": 15,
              "ivDef": 15,
              "ivSta": 15,
              "level": 40.0,
              "isShadow": false,
              "fastMoveId": "COUNTER_FAST",
              "chargedMove1Id": "DYNAMIC_PUNCH",
              "unknownFutureField": "ignored"
            }
        """.trimIndent()
        val decoded = json.decodeFromString<SavedPokemon>(legacyJson)
        assertEquals("legacy-1", decoded.id)
        assertEquals("machamp", decoded.speciesId)
        assertNull(decoded.chargedMove2Id)
        assertEquals(MaxForm.NONE, decoded.maxForm)
        assertNull(decoded.gMaxType)
        assertFalse(decoded.hasGuard)
        assertFalse(decoded.hasSpirit)

        val upgraded = decoded.copy(
            chargedMove2Id = "ROCK_SLIDE",
            maxForm = MaxForm.DYNAMAX,
            hasGuard = true
        )
        assertEquals(upgraded, json.decodeFromString<SavedPokemon>(json.encodeToString(upgraded)))
    }
}
