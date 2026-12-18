package so.alaz.slate.crate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException

class PrizeItemsTest {
    @Test
    fun `an adapter field is read into the same reference as a prefixed itemId`() {
        val separate = PrizeItems.parse(listOf(mapOf("adapter" to "itemsadder", "itemId" to "cosmetics:astral_hook")))
        val repeated = PrizeItems.parse(listOf(mapOf("adapter" to "itemsadder", "itemId" to "itemsadder:cosmetics:astral_hook")))
        val prefixed = PrizeItems.parse(listOf(mapOf("itemId" to "ia:cosmetics:astral_hook")))

        val expected = CustomItemReference.parse("itemsadder:cosmetics:astral_hook")
        assertEquals(expected, separate.single().customItem)
        assertEquals(expected, repeated.single().customItem)
        assertEquals(expected, prefixed.single().customItem)
    }

    @Test
    fun `materials, amount suffixes and a vanilla adapter name no custom item`() {
        val items = PrizeItems.parse(
            listOf(
                "DIAMOND x 3",
                "diamond:3",
                mapOf("material" to "EMERALD", "amount" to 2),
                mapOf("adapter" to "vanilla", "material" to "GOLD_INGOT", "itemId" to "nexo:ruby"),
                mapOf("material" to "IRON_INGOT", "itemId" to "gems:ruby"),
            ),
        )

        assertEquals(listOf("DIAMOND x 3", "diamond:3", "EMERALD", "GOLD_INGOT", "IRON_INGOT"), items.map { it.material })
        items.forEach { assertNull(it.customItem) }
        assertEquals(2, items[2].amount)
    }

    @Test
    fun `a craftengine id without a namespace and an mmoitems id without a type are refused`() {
        val craftEngine = assertThrows<InvalidItemReferenceException> {
            PrizeItems.parse(listOf(mapOf("adapter" to "craftengine", "itemId" to "topaz")))
        }
        assertEquals(
            "'craftengine:topaz' has no namespace; expected craftengine:<namespace>:<id>, such as craftengine:default:topaz",
            craftEngine.message,
        )
        val mmoItems = assertThrows<InvalidItemReferenceException> {
            PrizeItems.parse(listOf(mapOf("itemId" to "mmoitems:CUTLASS")))
        }
        assertEquals(
            "'mmoitems:CUTLASS' has no item type; expected mmoitems:<TYPE>:<ID>, such as mmoitems:SWORD:CUTLASS",
            mmoItems.message,
        )
    }

    @Test
    fun `an adapter that names no item plugin or comes without an itemId is refused`() {
        assertThrows<InvalidItemReferenceException> { PrizeItems.customItemOf("mythic", "ruby") }
        assertThrows<InvalidItemReferenceException> { PrizeItems.customItemOf("nexo", null) }
    }
}
