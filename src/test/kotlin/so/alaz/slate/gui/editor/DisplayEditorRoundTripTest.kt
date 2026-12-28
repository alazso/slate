package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.display.CrateDisplayConfig
import so.alaz.slate.display.CrateItemDisplayConfig

/**
 * Each field of the display editor, which the Display tab of the crate editor opens, set through its tile and the
 * answer to its ask and saved with Save Display Changes, writes the crate file, and the file is parsed back to the
 * crate before the change with only that field changed. Runs on weighted and percent crates, each with and without a
 * reward that gives a currency grant.
 */
class DisplayEditorRoundTripTest {
    @ParameterizedTest
    @EnumSource(RoundTripCrate::class)
    fun `each display editor field round trips`(fixture: RoundTripCrate) = EditorRoundTrip(fixture.yaml()).use { trip ->
        trip.open(CrateEditorGui(trip.crate()))
        trip.click(DISPLAY_TAB)
        trip.click(OPEN_DISPLAY_EDITOR)
        assertTrue(trip.menu() is DisplayEditorGui, "the Display tab opens the display editor")

        trip.changes(display { copy(enabled = true) }) { trip.click(ENABLED); trip.click(SAVE) }
        trip.changes(display { copy(viewRange = 48f) }) { trip.ask(VIEW_RANGE, "48"); trip.click(SAVE) }
        trip.changes(display { copy(billboard = Display.Billboard.VERTICAL) }) { trip.ask(BILLBOARD, "vertical"); trip.click(SAVE) }
        trip.changes(display { copy(lines = listOf("<gold>Alpha</gold>", "", "<gray>Right-click to open</gray>")) }) {
            trip.ask(LINES, "<gold>Alpha</gold> |  | <gray>Right-click to open</gray>")
            trip.click(SAVE)
        }
        trip.changes(display { copy(lineSpacing = 0.4) }) { trip.ask(LINE_SPACING, "0.4"); trip.click(SAVE) }
        trip.changes(item { copy(enabled = false) }) { trip.click(ITEM_ENABLED); trip.click(SAVE) }
        trip.changes(item { copy(material = Material.ENDER_CHEST) }) { trip.ask(ITEM_MATERIAL, "ender_chest"); trip.click(SAVE) }
        trip.changes(item { copy(heightOffset = 2.5) }) { trip.ask(ITEM_OFFSET, "2.5"); trip.click(SAVE) }
        trip.changes(item { copy(scale = 1.5f) }) { trip.ask(ITEM_SCALE, "1.5"); trip.click(SAVE) }
        trip.changes(item { copy(transform = ItemDisplay.ItemDisplayTransform.GROUND) }) {
            trip.ask(ITEM_TRANSFORM, "ground")
            trip.click(SAVE)
        }
        trip.changes(display { copy(enabled = false, lines = emptyList()) }) {
            trip.click(ENABLED)
            trip.ask(LINES, "")
            trip.click(SAVE)
        }
        trip.unchanged {
            trip.refuse(VIEW_RANGE, "far")
            trip.refuse(VIEW_RANGE, "-4")
            trip.refuse(BILLBOARD, "sideways")
            trip.refuse(LINE_SPACING, "0")
            trip.refuse(ITEM_MATERIAL, "stick of truth")
            trip.refuse(ITEM_OFFSET, "high")
            trip.refuse(ITEM_SCALE, "0")
            trip.refuse(ITEM_TRANSFORM, "upside")
            trip.click(SAVE)
        }
    }

    /** The crate with its display changed by [change]. */
    private fun display(change: CrateDisplayConfig.() -> CrateDisplayConfig): (CrateDefinition) -> CrateDefinition =
        { it.copy(display = it.display.change()) }

    /** The crate with the item of its display changed by [change]. */
    private fun item(change: CrateItemDisplayConfig.() -> CrateItemDisplayConfig): (CrateDefinition) -> CrateDefinition =
        { it.copy(display = it.display.copy(item = it.display.item.change())) }

    private companion object {
        const val DISPLAY_TAB = 14
        const val OPEN_DISPLAY_EDITOR = 32

        const val ENABLED = 19
        const val VIEW_RANGE = 20
        const val BILLBOARD = 21
        const val LINES = 22
        const val LINE_SPACING = 23
        const val ITEM_ENABLED = 28
        const val ITEM_MATERIAL = 29
        const val ITEM_OFFSET = 30
        const val ITEM_SCALE = 31
        const val ITEM_TRANSFORM = 32
        const val SAVE = 33
    }
}
