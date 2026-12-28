package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider

/**
 * Each field of the key editor, which the Keys tab of the crate editor opens, set through its tile and the answer to
 * its ask and saved with Save Key Changes, writes the crate file, and the file is parsed back to the crate before the
 * change with only that field changed. Runs on weighted and percent crates, each with and without a reward that gives
 * a currency grant.
 */
class KeyEditorRoundTripTest {
    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each key editor field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(KEYS_TAB)
        trip.click(OPEN_KEY_EDITOR)
        assertTrue(trip.menu() is KeyEditorGui, "the Keys tab opens the key editor")

        trip.changes(key { copy(name = "<aqua>Shiny Key</aqua>") }) { trip.ask(NAME, "<aqua>Shiny Key</aqua>"); trip.click(SAVE) }
        trip.changes(key { copy(lore = listOf("<gray>One</gray>", "", "<gray>Two</gray>")) }) {
            trip.ask(LORE, "<gray>One</gray> |  | <gray>Two</gray>")
            trip.click(SAVE)
        }
        trip.changes(key { copy(material = Material.ENDER_EYE) }) { trip.ask(MATERIAL, "ender_eye"); trip.click(SAVE) }
        trip.changes(key { copy(glowing = true) }) { trip.click(GLOWING); trip.click(SAVE) }
        trip.changes(key { copy(customModelData = listOf(26101f, 2.5f)) }) { trip.ask(MODEL_DATA, "26101, 2.5"); trip.click(SAVE) }
        trip.changes(key { copy(customItemId = "minecraft:ominous_trial_key") }) {
            trip.ask(ITEM_MODEL, "minecraft:ominous_trial_key")
            trip.click(SAVE)
        }
        assertEquals(KeyProvider.entries.drop(1), PROVIDER_ITEM_IDS.keys.toList(), "an item id for each item plugin")
        for ((provider, id) in PROVIDER_ITEM_IDS) {
            trip.changes(key { copy(provider = provider, providerItemId = id) }) {
                trip.click(PROVIDER)
                trip.ask(ITEM_ID, id)
                trip.click(SAVE)
            }
        }
        trip.changes(key { copy(provider = KeyProvider.Vanilla, providerItemId = null) }) {
            trip.click(PROVIDER)
            trip.ask(ITEM_ID, "")
            trip.click(SAVE)
        }
        trip.changes(key { copy(lore = emptyList(), customModelData = emptyList(), customItemId = null) }) {
            trip.ask(LORE, "")
            trip.ask(MODEL_DATA, "")
            trip.ask(ITEM_MODEL, "")
            trip.click(SAVE)
        }
        trip.changes(key { copy(glowing = false, material = Material.TRIPWIRE_HOOK) }) {
            trip.click(GLOWING)
            trip.ask(MATERIAL, "TRIPWIRE_HOOK")
            trip.click(SAVE)
        }
        trip.unchanged {
            assertEquals(listOf("Invalid material: stick of truth"), trip.refuse(MATERIAL, "stick of truth"))
            assertEquals(listOf("Invalid model data. Use numeric values only."), trip.refuse(MODEL_DATA, "one, two"))
            trip.click(SAVE)
        }
    }

    /** The crate with its key changed by [change]. */
    private fun key(change: KeyDefinition.() -> KeyDefinition): (CrateDefinition) -> CrateDefinition =
        { it.copy(keyDefinition = it.keyDefinition.change()) }

    private companion object {
        const val KEYS_TAB = 10
        const val OPEN_KEY_EDITOR = 31

        const val NAME = 19
        const val LORE = 20
        const val MATERIAL = 21
        const val GLOWING = 22
        const val PROVIDER = 23
        const val ITEM_ID = 24
        const val MODEL_DATA = 25
        const val ITEM_MODEL = 28
        const val SAVE = 30

        /** An item id of each item plugin's provider, in the order the Provider field goes through them. */
        val PROVIDER_ITEM_IDS = linkedMapOf(
            KeyProvider.Nexo to "ruby",
            KeyProvider.ItemsAdder to "gems:ruby",
            KeyProvider.Oraxen to "ruby",
            KeyProvider.CraftEngine to "default:topaz",
            KeyProvider.MMOItems to "SWORD:CUTLASS",
            KeyProvider.HeadDatabase to "1234",
        )
    }
}
