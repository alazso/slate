package so.alaz.slate.crate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException

class PrizeItemsTest {
    @Test
    fun `a provider field is read into the same reference as a prefixed item-id`() {
        val separate = PrizeItems.parse(listOf(mapOf("provider" to "itemsadder", "item-id" to "cosmetics:astral_hook")))
        val repeated = PrizeItems.parse(listOf(mapOf("provider" to "itemsadder", "item-id" to "itemsadder:cosmetics:astral_hook")))
        val prefixed = PrizeItems.parse(listOf(mapOf("item-id" to "ia:cosmetics:astral_hook")))

        val expected = CustomItemReference.parse("itemsadder:cosmetics:astral_hook")
        assertEquals(expected, separate.single().customItem)
        assertEquals(expected, repeated.single().customItem)
        assertEquals(expected, prefixed.single().customItem)
    }

    @Test
    fun `materials, amount suffixes and a vanilla provider name no custom item`() {
        val items = PrizeItems.parse(
            listOf(
                "DIAMOND x 3",
                "diamond:3",
                mapOf("material" to "EMERALD", "amount" to 2),
                mapOf("provider" to "vanilla", "material" to "GOLD_INGOT", "item-id" to "nexo:ruby"),
                mapOf("material" to "IRON_INGOT", "item-id" to "gems:ruby"),
            ),
        )

        assertEquals(listOf("DIAMOND x 3", "diamond:3", "EMERALD", "GOLD_INGOT", "IRON_INGOT"), items.map { it.material })
        items.forEach { assertNull(it.customItem) }
        assertEquals(2, items[2].amount)
    }

    @Test
    fun `a craftengine id without a namespace and an mmoitems id without a type are refused`() {
        val craftEngine = assertThrows<InvalidItemReferenceException> {
            PrizeItems.parse(listOf(mapOf("provider" to "craftengine", "item-id" to "topaz")))
        }
        assertEquals(
            "'craftengine:topaz' has no namespace; expected craftengine:<namespace>:<id>, such as craftengine:default:topaz",
            craftEngine.message,
        )
        val mmoItems = assertThrows<InvalidItemReferenceException> {
            PrizeItems.parse(listOf(mapOf("item-id" to "mmoitems:CUTLASS")))
        }
        assertEquals(
            "'mmoitems:CUTLASS' has no item type; expected mmoitems:<TYPE>:<ID>, such as mmoitems:SWORD:CUTLASS",
            mmoItems.message,
        )
    }

    @Test
    fun `a provider that names no item plugin or comes without an item-id is refused`() {
        assertThrows<InvalidItemReferenceException> { PrizeItems.customItemOf("mythic", "ruby") }
        assertThrows<InvalidItemReferenceException> { PrizeItems.customItemOf("nexo", null) }
    }

    @Test
    fun `an item map reads custom-model-data and item-model as the key section names them`() {
        val item = PrizeItems.parse(
            listOf(
                mapOf(
                    "material" to "DIAMOND",
                    "custom-model-data" to listOf(1.5, 2),
                    "item-model" to " minecraft:heart_of_the_sea ",
                ),
            ),
        ).single()

        assertEquals(listOf(1.5f, 2f), item.customModelData)
        assertEquals("minecraft:heart_of_the_sea", item.itemModel)
        assertNull(PrizeItems.parse(listOf(mapOf("material" to "DIAMOND", "item-model" to " "))).single().itemModel)
    }

    @Test
    fun `an item map reads one number as custom-model-data, as the key section does`() {
        val item = PrizeItems.parse(listOf(mapOf("material" to "DIAMOND", "custom-model-data" to 26301))).single()

        assertEquals(listOf(26301f), item.customModelData)
        assertEquals(
            emptyList<Float>(),
            PrizeItems.parse(listOf(mapOf("material" to "DIAMOND", "custom-model-data" to "26301"))).single().customModelData,
        )
    }
}
