package so.alaz.slate.crate

import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.taffy.hooks.CustomItemPlugin

class KeyProviderTest {
    @Test
    fun `every custom item plugin has a key provider saved under the plugin's key`() {
        CustomItemPlugin.entries.forEach { plugin ->
            val provider = KeyProvider.of(plugin)
            assertEquals(plugin, provider?.plugin, plugin.name)
            assertEquals(plugin.key(), provider?.providerId, plugin.name)
        }
        assertEquals(CustomItemPlugin.entries.size + 1, KeyProvider.entries.size)
    }

    @Test
    fun `parse reads every plugin key and alias in any letter case`() {
        val expected = mapOf(
            "vanilla" to KeyProvider.Vanilla,
            "nexo" to KeyProvider.Nexo,
            "itemsadder" to KeyProvider.ItemsAdder,
            "ia" to KeyProvider.ItemsAdder,
            "oraxen" to KeyProvider.Oraxen,
            "craftengine" to KeyProvider.CraftEngine,
            "mmoitems" to KeyProvider.MMOItems,
            "headdatabase" to KeyProvider.HeadDatabase,
            "hdb" to KeyProvider.HeadDatabase,
            " HDB " to KeyProvider.HeadDatabase,
            "Oraxen" to KeyProvider.Oraxen,
            "MMOItems" to KeyProvider.MMOItems,
        )
        expected.forEach { (raw, provider) -> assertEquals(provider, KeyProvider.parse(raw), raw) }
    }

    @Test
    fun `parse reads a missing or blank provider as vanilla and an unknown one as nothing`() {
        assertEquals(KeyProvider.Vanilla, KeyProvider.parse(null))
        assertEquals(KeyProvider.Vanilla, KeyProvider.parse("  "))
        assertNull(KeyProvider.parse("mythic"))
    }

    @Test
    fun `a crate key with no provider takes the plugin its item id names, and a provider that is set wins`() {
        assertEquals(KeyProvider.Nexo, KeyProvider.of(null, "nexo:ruby"))
        assertEquals(KeyProvider.ItemsAdder, KeyProvider.of(" ", " ia:gems:ruby "))
        assertEquals(KeyProvider.HeadDatabase, KeyProvider.of(null, "HDB:1234"))
        assertEquals(KeyProvider.Vanilla, KeyProvider.of(null, "ruby"))
        assertEquals(KeyProvider.Vanilla, KeyProvider.of(null, "mythic:ruby"))
        assertEquals(KeyProvider.Vanilla, KeyProvider.of(null, null))
        assertEquals(KeyProvider.Vanilla, KeyProvider.of("vanilla", "nexo:ruby"))
        assertEquals(KeyProvider.Oraxen, KeyProvider.of("oraxen", "nexo:ruby"))
        assertNull(KeyProvider.of("mythic", "nexo:ruby"))
        assertEquals(
            CustomItemReference(CustomItemPlugin.NEXO, "ruby"),
            key(checkNotNull(KeyProvider.of(null, "nexo:ruby")), "nexo:ruby").customItem(),
        )
    }

    @Test
    fun `accepted names vanilla and every plugin key with its alias`() {
        assertEquals(
            "vanilla, nexo, itemsadder (or ia), oraxen, craftengine, mmoitems, headdatabase (or hdb)",
            KeyProvider.accepted(),
        )
    }

    @Test
    fun `an oraxen, mmoitems or headdatabase key reads its item id with or without the plugin key`() {
        assertEquals(CustomItemReference(CustomItemPlugin.ORAXEN, "ruby_key"), key(KeyProvider.Oraxen, "ruby_key").customItem())
        assertEquals(CustomItemReference(CustomItemPlugin.ORAXEN, "ruby_key"), key(KeyProvider.Oraxen, "oraxen:ruby_key").customItem())
        assertEquals(
            CustomItemReference(CustomItemPlugin.MMOITEMS, "MISCELLANEOUS:CRATE_KEY"),
            key(KeyProvider.MMOItems, "mmoitems:MISCELLANEOUS:CRATE_KEY").customItem(),
        )
        assertEquals(CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"), key(KeyProvider.HeadDatabase, "1234").customItem())
        assertEquals(CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"), key(KeyProvider.HeadDatabase, "hdb:1234").customItem())
        assertEquals(
            CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234"),
            key(KeyProvider.HeadDatabase, "headdatabase:1234").customItem(),
        )
    }

    @Test
    fun `an mmoitems key id without a type is refused`() {
        val refused = assertThrows<InvalidItemReferenceException> { key(KeyProvider.MMOItems, "CRATE_KEY").customItem() }

        assertEquals(
            "'mmoitems:CRATE_KEY' has no item type; expected mmoitems:<TYPE>:<ID>, such as mmoitems:SWORD:CUTLASS",
            refused.message,
        )
    }

    private fun key(provider: KeyProvider, providerItemId: String) = KeyDefinition(
        name = "Key",
        lore = emptyList(),
        material = Material.TRIPWIRE_HOOK,
        customModelData = emptyList(),
        customItemId = null,
        provider = provider,
        providerItemId = providerItemId,
        glowing = false,
    )
}
