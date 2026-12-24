package so.alaz.slate.prize

import kotlin.random.Random
import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.probability.SelectionDefinition
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure

class PrizeEngineImplTest {
    @Test
    fun `seeded random gives deterministic picks`() {
        val prizes = listOf(
            prize("a", 1, "common"),
            prize("b", 5, "rare"),
            prize("c", 10, "legendary"),
        )
        val crate = testCrate(prizes)

        val picksA = (1..5).map { PrizeEngineImpl(Random(7)).select(crate).prize!!.id }
        val picksB = (1..5).map { PrizeEngineImpl(Random(7)).select(crate).prize!!.id }
        assertEquals(picksA, picksB)
    }

    @Test
    fun `pity tier selection constrains pool`() {
        val engine = PrizeEngineImpl(Random(7))
        val prizes = listOf(prize("a", 1, "common"), prize("b", 1, "rare"), prize("c", 1, "rare"))
        val crate = testCrate(
            prizes,
            selection = SelectionDefinition(mode = SelectionMode.WEIGHTED, structure = SelectionStructure.TIERS),
        )
        val pick = engine.select(crate, pityTier = "rare", pityCount = 10).prize
        assertEquals(true, pick?.tier == "rare")
    }

    @Test
    fun `empty prize list returns empty result`() {
        val engine = PrizeEngineImpl()
        val crate = testCrate(emptyList())
        val selection = engine.select(crate)
        assertEquals(null, selection.prize)
        assertEquals(null, selection.rollValue)
        assertEquals(null, selection.effectiveChance)
    }

    @Test
    fun `a selection records its seed, first draw and chance, and the seed gives the same prize again`() {
        val prizes = listOf(prize("a", 1, "common"), prize("b", 3, "rare"))
        val crate = testCrate(prizes)

        val selections = (1..20).map { PrizeEngineImpl(Random(it)).select(crate) }

        selections.forEach { selection ->
            val value = checkNotNull(selection.rollValue)
            assertTrue(value >= 0.0 && value < 1.0) { "roll value $value" }
            val expected = if (value < 0.25) "a" else "b"
            assertEquals(expected, selection.prize?.id)
            assertEquals(if (expected == "a") 0.25 else 0.75, selection.effectiveChance)
            assertEquals(value, kotlin.random.Random(selection.seed).nextDouble())
        }
        assertTrue(selections.map { it.prize?.id }.toSet() == setOf("a", "b"))
    }

    @Test
    fun `a pity selection records the chance within the guaranteed tier`() {
        val prizes = listOf(prize("a", 1, "common"), prize("b", 1, "rare"), prize("c", 3, "rare"))
        val crate = testCrate(
            prizes,
            selection = SelectionDefinition(mode = SelectionMode.WEIGHTED, structure = SelectionStructure.TIERS),
        )

        val selection = PrizeEngineImpl(Random(11)).select(crate, pityTier = "rare", pityCount = 4)

        val expected = if (checkNotNull(selection.rollValue) < 0.25) "b" else "c"
        assertEquals(expected, selection.prize?.id)
        assertEquals(if (expected == "b") 0.25 else 0.75, selection.effectiveChance)
    }

    private fun prize(id: String, weight: Int, tier: String?) = Prize(
        id = id,
        name = id,
        tier = tier,
        weight = weight,
        broadcast = false,
        broadcastMessage = "",
        items = emptyList(),
        commands = emptyList(),
        messages = emptyList(),
    )

    private fun testCrate(
        prizes: List<Prize>,
        selection: SelectionDefinition = SelectionDefinition(),
    ) = CrateDefinition(
        id = "test",
        name = "Test",
        type = CrateType.Unknown,
        keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
        prizes = prizes,
        tiers = mapOf("common" to so.alaz.slate.crate.PrizeTier("common", "Common", 1), "rare" to so.alaz.slate.crate.PrizeTier("rare", "Rare", 1), "legendary" to so.alaz.slate.crate.PrizeTier("legendary", "Legendary", 1)),
        selection = selection,
    )
}
