package com.pogooverlay.app.core.pokebox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PokeboxBackupTest {

    private fun samplePokemon(
        id: String,
        speciesId: String = "tyranitar",
        cp: Int = 3834,
        ivAtk: Int = 15,
        ivDef: Int = 15,
        ivSta: Int = 15,
        fastMoveId: String? = "SMACK_DOWN_FAST",
        chargedMove1Id: String? = "BRUTAL_SWING",
        chargedMove2Id: String? = "STONE_EDGE",
        isShadow: Boolean = false,
        maxForm: MaxForm = MaxForm.NONE,
        gMaxType: String? = null,
        hasGuard: Boolean = false,
        hasSpirit: Boolean = false,
    ) = SavedPokemon(
        id = id,
        speciesId = speciesId,
        pokebattlerId = speciesId.uppercase(),
        nickname = "Main",
        cp = cp,
        hp = 180,
        ivAtk = ivAtk,
        ivDef = ivDef,
        ivSta = ivSta,
        level = 40.0,
        isShadow = isShadow,
        isPurified = false,
        isLucky = true,
        isMegaCapable = true,
        fastMoveId = fastMoveId,
        chargedMove1Id = chargedMove1Id,
        chargedMove2Id = chargedMove2Id,
        savedAtMs = 1_700_000_000_000L,
        maxForm = maxForm,
        gMaxType = gMaxType,
        hasGuard = hasGuard,
        hasSpirit = hasSpirit,
    )

    @Test
    fun encodeAndDecodeBackupJson_roundTripsAllFields() {
        val list = listOf(
            samplePokemon(
                id = "p1",
                speciesId = "charizard",
                cp = 3266,
                maxForm = MaxForm.GIGANTAMAX,
                gMaxType = "FIRE",
                hasGuard = true,
                hasSpirit = true,
            ),
            samplePokemon(id = "p2", isShadow = true),
        )
        val encoded = PokeboxRepository.encodeBackupJson(list, exportedAtEpochMs = 1_750_000_000_000L)
        assertTrue(encoded.contains("\"schemaVersion\""))
        assertTrue(encoded.contains("\"count\": 2"))

        val decoded = PokeboxRepository.decodeBackupJson(encoded)
        assertTrue(decoded.isSuccess)
        assertEquals(list, decoded.getOrThrow())
    }

    @Test
    fun decodeBackupJson_supportsLegacyRawArray() {
        val legacyJson = """
            [
              {
                "id": "old-1",
                "speciesId": "machamp",
                "pokebattlerId": "MACHAMP",
                "cp": 3056,
                "ivAtk": 15,
                "ivDef": 14,
                "ivSta": 15,
                "level": 40.0
              }
            ]
        """.trimIndent()
        val decoded = PokeboxRepository.decodeBackupJson(legacyJson)
        assertTrue(decoded.isSuccess)
        val items = decoded.getOrThrow()
        assertEquals(1, items.size)
        assertEquals("machamp", items[0].speciesId)
        assertEquals(null, items[0].chargedMove2Id)
        assertEquals(MaxForm.NONE, items[0].maxForm)
    }

    @Test
    fun decodeBackupJson_rejectsInvalidPayloads() {
        assertTrue(PokeboxRepository.decodeBackupJson("").isFailure)
        assertTrue(PokeboxRepository.decodeBackupJson("   ").isFailure)
        assertTrue(PokeboxRepository.decodeBackupJson("<html><body>Oops</body></html>").isFailure)
        assertTrue(PokeboxRepository.decodeBackupJson("not json").isFailure)

        val blankSpecies = """[{"id":"a","speciesId":"","pokebattlerId":"X","cp":1000,"ivAtk":10,"ivDef":10,"ivSta":10,"level":20.0}]"""
        assertTrue(PokeboxRepository.decodeBackupJson(blankSpecies).isFailure)

        val badCp = """[{"id":"a","speciesId":"mewtwo","pokebattlerId":"MEWTWO","cp":0,"ivAtk":10,"ivDef":10,"ivSta":10,"level":20.0}]"""
        assertTrue(PokeboxRepository.decodeBackupJson(badCp).isFailure)

        val oversized = "a".repeat(PokeboxRepository.MAX_BACKUP_BYTES + 1)
        assertTrue(PokeboxRepository.decodeBackupJson(oversized).isFailure)
    }

    @Test
    fun mergePokemonLists_mergesByIdAndFingerprintWithoutLosingExisting() {
        val existingA = samplePokemon(id = "a", speciesId = "tyranitar", cp = 3834)
        val existingB = samplePokemon(id = "b", speciesId = "dragonite", cp = 3792)

        val incomingSameIdUpdated = existingA.copy(nickname = "Updated")
        val incomingSameFingerprintDifferentId = existingB.copy(id = "other-b")
        val incomingNew = samplePokemon(id = "c", speciesId = "mewtwo", cp = 4178)

        val (merged, result) = PokeboxRepository.mergePokemonLists(
            existing = listOf(existingA, existingB),
            incoming = listOf(incomingSameIdUpdated, incomingSameFingerprintDifferentId, incomingNew),
            mode = PokeboxImportMode.MERGE,
        )

        assertEquals(PokeboxImportMode.MERGE, result.mode)
        assertEquals(3, result.totalAfter)
        assertEquals(1, result.addedCount)
        assertEquals(1, result.updatedCount)
        assertEquals(listOf("mewtwo", "tyranitar", "dragonite"), merged.map { it.speciesId })
        assertEquals("Updated", merged.first { it.id == "a" }.nickname)
        assertEquals("b", merged.first { it.speciesId == "dragonite" }.id)
    }

    @Test
    fun mergePokemonLists_replaceReplacesEverything() {
        val existing = listOf(samplePokemon(id = "old", speciesId = "gengar", cp = 2878))
        val incoming = listOf(samplePokemon(id = "new1", speciesId = "mewtwo", cp = 4178))

        val (replaced, result) = PokeboxRepository.mergePokemonLists(
            existing = existing,
            incoming = incoming,
            mode = PokeboxImportMode.REPLACE,
        )

        assertEquals(PokeboxImportMode.REPLACE, result.mode)
        assertEquals(1, result.totalAfter)
        assertEquals(1, result.addedCount)
        assertEquals(0, result.updatedCount)
        assertEquals(listOf("new1"), replaced.map { it.id })
    }
}
