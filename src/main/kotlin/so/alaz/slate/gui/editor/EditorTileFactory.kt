package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.SlateText

internal object EditorTileFactory {
    /**
     * A tile named [title] with [subtitle] above a click hint, both MiniMessage written in Slate's code and rendered
     * with [values] as [SlateText.code] renders them.
     */
    fun actionTile(
        material: Material,
        title: String,
        subtitle: String,
        values: Map<String, Any?> = emptyMap(),
        onClick: suspend (GuiClickContext) -> Unit,
    ): StaticSlot {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(SlateText.code(title, values))
            meta.lore(
                listOf(
                    subtitle,
                    "<dark_gray>Click to edit</dark_gray>",
                ).map { SlateText.code(it, values) },
            )
        }
        return StaticSlot(item, onClick)
    }
}
