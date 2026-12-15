package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.hooks.CustomItemPlugin

class KeyEditorDraftTest {
    @Test
    fun `writeToYaml writes key fields and clears nullable values`() {
        val yaml = YamlConfiguration()
        val draft = draft(provider = KeyProvider.Vanilla, providerItemId = "")

        draft.writeToYaml(yaml)

        assertEquals("<yellow>Example Key</yellow>", yaml.getString("key.name"))
        assertEquals(listOf("<gray>Line 1</gray>"), yaml.getStringList("key.lore"))
        assertEquals("TRIPWIRE_HOOK", yaml.getString("key.material"))
        assertEquals("vanilla", yaml.getString("key.provider"))
        assertEquals(true, yaml.getBoolean("key.glowing"))
        assertNull(yaml.get("key.providerItemId"))
        assertNull(yaml.get("key.customItemId"))
        assertNull(yaml.get("key.customModelData"))
    }

    @Test
    fun `the provider picker cycles through vanilla and every item plugin`() {
        val offered = generateSequence(KeyProvider.Vanilla) { current ->
            KeyEditorDraft.nextProvider(current).takeUnless { it == KeyProvider.Vanilla }
        }.toList()

        assertEquals(
            listOf("vanilla", "nexo", "itemsadder", "oraxen", "craftengine", "mmoitems", "headdatabase"),
            offered.map { it.providerId },
        )
        assertEquals(CustomItemPlugin.entries.toSet(), offered.mapNotNull { it.plugin }.toSet())
    }

    @Test
    fun `an oraxen, mmoitems or headdatabase key is saved and previewed through its plugin`() {
        val expected = mapOf(
            KeyProvider.Oraxen to ("ruby_key" to CustomItemReference(CustomItemPlugin.ORAXEN, "ruby_key")),
            KeyProvider.MMOItems to
                ("MISCELLANEOUS:CRATE_KEY" to CustomItemReference(CustomItemPlugin.MMOITEMS, "MISCELLANEOUS:CRATE_KEY")),
            KeyProvider.HeadDatabase to ("hdb:1234" to CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234")),
        )
        expected.forEach { (provider, entry) ->
            val (id, reference) = entry
            val yaml = YamlConfiguration()
            val draft = draft(provider = provider, providerItemId = id)

            draft.writeToYaml(yaml)

            assertEquals(provider.providerId, yaml.getString("key.provider"))
            assertEquals(id, yaml.getString("key.providerItemId"))
            assertEquals(provider, KeyProvider.parse(yaml.getString("key.provider")))
            assertEquals(reference, draft.toBuildRequest(includeTextOverlay = false).customItem)
        }
    }

    @Test
    fun `the provider tile names every provider and the selected provider's id form`() {
        val providers = "vanilla, nexo, itemsadder, oraxen, craftengine, mmoitems, headdatabase"

        assertEquals(
            MessageKeys.GUI_KEY_EDITOR_PROVIDER_VANILLA_LORE to mapOf("providers" to providers),
            draft(provider = KeyProvider.Vanilla).providerDetails(),
        )
        assertEquals(
            MessageKeys.GUI_KEY_EDITOR_PROVIDER_LORE to mapOf("providers" to providers, "form" to "mmoitems:<TYPE>:<ID>"),
            draft(provider = KeyProvider.MMOItems).providerDetails(),
        )
        assertEquals(
            MessageKeys.GUI_KEY_EDITOR_PROVIDER_LORE to mapOf("providers" to providers, "form" to "hdb:<id>"),
            draft(provider = KeyProvider.HeadDatabase).providerDetails(),
        )
        assertEquals(
            MessageKeys.GUI_KEY_EDITOR_PROVIDER_LORE to mapOf("providers" to providers, "form" to "oraxen:<id>"),
            draft(provider = KeyProvider.Oraxen).providerDetails(),
        )
    }

    private fun draft(provider: KeyProvider, providerItemId: String? = null) = KeyEditorDraft(
        name = "<yellow>Example Key</yellow>",
        lore = listOf("<gray>Line 1</gray>"),
        material = Material.TRIPWIRE_HOOK,
        customModelData = emptyList(),
        customItemId = "",
        provider = provider,
        providerItemId = providerItemId,
        glowing = true,
    )
}
