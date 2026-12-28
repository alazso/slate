package so.alaz.slate.util

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.NamespacedKey
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.SlateCustomItems
import so.alaz.taffy.hooks.CustomItems

class ItemUtilTest {
    @Test
    fun `describeData reads a byte value without reading it as a string`() {
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        val key = NamespacedKey("slate", "is_slate_key")
        every { pdc.has(key, PersistentDataType.BYTE) } returns true
        every { pdc.get(key, PersistentDataType.BYTE) } returns 1.toByte()

        assertEquals("1", ItemUtil.describeData(pdc, key))
        verify(exactly = 0) { pdc.get(key, PersistentDataType.STRING) }
    }

    @Test
    fun `describeData reads a string value`() {
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        val key = NamespacedKey("slate", "crate_id")
        every { pdc.has(key, PersistentDataType.STRING) } returns true
        every { pdc.get(key, PersistentDataType.STRING) } returns "nebula_vault"

        assertEquals("nebula_vault", ItemUtil.describeData(pdc, key))
    }

    @Test
    fun `describeData reports a type it cannot format`() {
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        val key = NamespacedKey("other", "nested")

        assertEquals("<unsupported type>", ItemUtil.describeData(pdc, key))
    }

    @Test
    fun `a serialized prize item that does not decode names the prize and the reason`() {
        val refused = assertThrows<IllegalStateException> {
            ItemUtil.expandPrizeItem(PrizeItem(serialized = "serialized:not base64"), "gem")
        }

        assertEquals(
            "The serialized prize item in prize 'gem' does not decode: Item reference holds invalid base64 after " +
                "'serialized:': Illegal base64 character 20",
            refused.message,
        )
    }

    @Test
    fun `a custom prize item that is not built names the item, the reason and the prize`() {
        val items = mockk<CustomItems>()
        every { items.build("nexo:ruby") } returns CustomItems.Built(null, CustomItems.Built.Reason.NOT_READY)
        SlateCustomItems.hold(items)
        try {
            val refused = assertThrows<IllegalStateException> {
                ItemUtil.expandPrizeItem(PrizeItem(customItem = CustomItemReference.parse("nexo:ruby")), "gem")
            }

            assertEquals(
                "Prize item nexo:ruby was not built: Nexo is still loading its items (NOT_READY) in prize 'gem'",
                refused.message,
            )
        } finally {
            SlateCustomItems.hold(null)
        }
    }

    @Test
    fun `a vanilla prize item that is not built names its material and the prize`() {
        val refused = assertThrows<IllegalStateException> { ItemUtil.expandPrizeItem(PrizeItem(material = " "), "gem") }

        assertEquals("Invalid prize item ' ' in prize 'gem'", refused.message)
    }
}
