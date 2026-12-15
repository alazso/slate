package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.gui.GuiText
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.message.SlateText

internal object KeyEditorPreviewResolver {
    /**
     * The key item the draft describes, with its name and lore rendered for [player] on the thread that owns
     * [player], or for no viewer when [player] is gone.
     */
    suspend fun buildPreview(draft: KeyEditorDraft, player: Player): ItemStack {
        val base = ItemFactory.buildVisual(
            request = draft.toBuildRequest(includeTextOverlay = false),
            fallbackMaterial = draft.material.takeIf { it != Material.AIR } ?: Material.TRIPWIRE_HOOK,
        )
        val (name, lore) = GuiText.forViewer(player) { viewer ->
            val render = { input: String -> if (viewer == null) SlateText.owner(input) else SlateText.owner(input, viewer) }
            draft.name.takeIf { it.isNotBlank() }?.let(render) to draft.lore.map(render)
        }
        base.editMeta { meta ->
            name?.let { meta.displayName(it) }
            meta.lore(lore)
        }
        return base
    }
}
