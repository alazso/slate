package so.alaz.slate.item

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.taffy.hooks.CustomItemPlugin

class CustomItemReferenceTest {
    @Test
    fun `parse reads every plugin key and alias`() {
        val cases = listOf(
            "nexo:ruby" to CustomItemReference(CustomItemPlugin.NEXO, "ruby"),
            "itemsadder:gems:ruby" to CustomItemReference(CustomItemPlugin.ITEMSADDER, "gems:ruby"),
            "ia:gems:ruby" to CustomItemReference(CustomItemPlugin.ITEMSADDER, "gems:ruby"),
            "oraxen:ruby" to CustomItemReference(CustomItemPlugin.ORAXEN, "ruby"),
            "craftengine:default:topaz" to CustomItemReference(CustomItemPlugin.CRAFTENGINE, "default:topaz"),
            "mmoitems:SWORD:CUTLASS" to CustomItemReference(CustomItemPlugin.MMOITEMS, "SWORD:CUTLASS"),
            "hdb:1234" to CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"),
            "headdatabase:1234" to CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"),
            " NEXO:ruby " to CustomItemReference(CustomItemPlugin.NEXO, "ruby"),
        )
        cases.forEach { (text, expected) -> assertEquals(expected, CustomItemReference.parse(text), text) }
    }

    @Test
    fun `every plugin is covered by the parse cases`() {
        val parsed = listOf("nexo:a", "ia:a", "oraxen:a", "craftengine:a:b", "mmoitems:A:B", "hdb:1")
            .map { CustomItemReference.parse(it).plugin }
            .toSet()
        assertEquals(CustomItemPlugin.entries.toSet(), parsed)
    }

    @Test
    fun `text writes the plugin key`() {
        assertEquals("itemsadder:gems:ruby", CustomItemReference.parse("ia:gems:ruby").text)
        assertEquals("headdatabase:1234", CustomItemReference.parse("hdb:1234").text)
        assertEquals("mmoitems:SWORD:CUTLASS", CustomItemReference.parse("mmoitems:SWORD:CUTLASS").text)
    }

    @Test
    fun `a craftengine id without a namespace is refused with the expected form`() {
        listOf("craftengine:topaz", "craftengine:default:", "craftengine::topaz").forEach { text ->
            val refused = assertThrows<InvalidItemReferenceException>(text) { CustomItemReference.parse(text) }
            assertTrue(refused.message!!.contains("has no namespace"), refused.message)
            assertTrue(refused.message!!.contains("craftengine:<namespace>:<id>"), refused.message)
        }
    }

    @Test
    fun `an mmoitems id without a type is refused with the expected form`() {
        listOf("mmoitems:CUTLASS", "mmoitems:SWORD:", "mmoitems::CUTLASS").forEach { text ->
            val refused = assertThrows<InvalidItemReferenceException>(text) { CustomItemReference.parse(text) }
            assertTrue(refused.message!!.contains("has no item type"), refused.message)
            assertTrue(refused.message!!.contains("mmoitems:<TYPE>:<ID>"), refused.message)
        }
    }

    @Test
    fun `a reference that names no plugin or no id is refused`() {
        listOf("ruby", "gems:ruby", ":ruby", "", "nexo:", "nexo:  ").forEach { text ->
            assertThrows<InvalidItemReferenceException>(text) { CustomItemReference.parse(text) }
        }
    }

    @Test
    fun `of reads a provider field and drops a repeated plugin key`() {
        assertEquals(CustomItemReference(CustomItemPlugin.NEXO, "slate:key"), CustomItemReference.of("nexo", "slate:key"))
        assertEquals(
            CustomItemReference(CustomItemPlugin.ITEMSADDER, "keys/demo_key"),
            CustomItemReference.of("itemsadder", "itemsadder:keys/demo_key"),
        )
        assertEquals(
            CustomItemReference(CustomItemPlugin.ITEMSADDER, "gems:ruby"),
            CustomItemReference.of("ItemsAdder", "ia:gems:ruby"),
        )
        assertEquals(
            CustomItemReference(CustomItemPlugin.CRAFTENGINE, "default:topaz"),
            CustomItemReference.of("craftengine", "craftengine:default:topaz"),
        )
        assertEquals(
            CustomItemReference(CustomItemPlugin.MMOITEMS, "SWORD:CUTLASS"),
            CustomItemReference.of("mmoitems", "SWORD:CUTLASS"),
        )
        assertEquals(CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"), CustomItemReference.of("hdb", "1234"))
    }

    @Test
    fun `of refuses an unknown plugin and the same id forms as parse`() {
        assertThrows<InvalidItemReferenceException> { CustomItemReference.of("mythic", "ruby") }
        assertThrows<InvalidItemReferenceException> { CustomItemReference.of("craftengine", "topaz") }
        assertThrows<InvalidItemReferenceException> { CustomItemReference.of("mmoitems", "mmoitems:CUTLASS") }
        assertThrows<InvalidItemReferenceException> { CustomItemReference.of("nexo", " ") }
    }

    @Test
    fun `namesPlugin is true only for a known key or alias before a colon`() {
        assertTrue(CustomItemReference.namesPlugin("nexo:ruby"))
        assertTrue(CustomItemReference.namesPlugin("IA:gems:ruby"))
        assertFalse(CustomItemReference.namesPlugin("gems:ruby"))
        assertFalse(CustomItemReference.namesPlugin("ruby"))
        assertFalse(CustomItemReference.namesPlugin("diamond:3"))
    }
}
