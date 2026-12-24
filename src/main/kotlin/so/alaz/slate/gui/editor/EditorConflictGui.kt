package so.alaz.slate.gui.editor

import java.io.File
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.ReloadFileStatus
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.GuiText
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.MessageKeys

/**
 * The choice an editor save gets when the crate file [file] of [crateId] changed on disk after the edit started:
 * reload the file as it is on disk, or write [text], the file the edit made, over the file of revision
 * [currentRevision]. Either choice then opens the menu [reopen] builds for the crate in effect. An overwrite that
 * finds the file changed again opens this choice again for the new revision.
 */
class EditorConflictGui(
    private val crateId: String,
    private val file: File,
    private val text: String,
    private val currentRevision: String,
    private val reopen: (CrateDefinition) -> SlateGui,
) : SlateGui(
    title = GuiTitle.message(MessageKeys.GUI_EDITOR_CONFLICT_TITLE, mapOf("crate" to crateId)),
    rows = 3,
) {
    override suspend fun onBeforeOpen(player: Player) {
        val values = mapOf("crate" to crateId, "file" to ProbabilityCommandSupport.displayName(file))
        slot(INFO_SLOT, StaticSlot(tile(player, Material.PAPER, INFO_NAME, INFO_LORE, values)))
        slot(RELOAD_SLOT, StaticSlot(tile(player, Material.LIME_WOOL, RELOAD_NAME, RELOAD_LORE, values)) { reload(it) })
        slot(OVERWRITE_SLOT, StaticSlot(tile(player, Material.RED_WOOL, OVERWRITE_NAME, OVERWRITE_LORE, values)) { overwrite(it) })
        fillEmptySlots { EditorBackgroundSupport.fillerSlot() }
    }

    /** Loads [file] as it is on disk and opens the menu of the crate in effect. */
    internal suspend fun reload(context: GuiClickContext) {
        val player = context.player
        val writer = SlateAPI.crateWriter() ?: return CommandMessages.notInitialized(player)
        val outcome = writer.reload(listOf(file)).fileOutcomes[file.path]
        val values = mapOf("crate" to crateId, "file" to ProbabilityCommandSupport.displayName(file))
        if (outcome?.status == ReloadFileStatus.UPDATED) {
            GuiSounds.success(player)
            SlateAPI.messages()?.sendActionBar(player, MessageKeys.GUI_EDITOR_CONFLICT_RELOADED, values)
        } else {
            GuiSounds.denied(player)
            val reason = outcome?.details ?: outcome?.status?.name?.lowercase() ?: "the reload did not read it"
            CommandMessages.chat(player, MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_FAILED, values + ("reason" to reason))
        }
        openCrate(context)
    }

    /** Writes [text] over [file] when it still has the revision [currentRevision]. */
    internal suspend fun overwrite(context: GuiClickContext) {
        val player = context.player
        val writer = SlateAPI.crateWriter() ?: return CommandMessages.notInitialized(player)
        when (val result = writer.save(file, text, currentRevision)) {
            is CrateWriter.Result.Conflict -> {
                GuiSounds.denied(player)
                EditorNavigationSupport.openGui(context, EditorConflictGui(crateId, file, text, result.currentRevision, reopen))
            }
            else -> {
                if (ProbabilityCommandSupport.reportWrite(player, result)) {
                    GuiSounds.success(player)
                    SlateAPI.messages()?.sendActionBar(
                        player,
                        MessageKeys.GUI_EDITOR_CONFLICT_OVERWRITTEN,
                        mapOf("crate" to crateId, "file" to ProbabilityCommandSupport.displayName(file)),
                    )
                } else {
                    GuiSounds.denied(player)
                }
                openCrate(context)
            }
        }
    }

    private suspend fun openCrate(context: GuiClickContext) {
        val crate = SlateAPI.crateManager()?.byId(crateId)
        EditorNavigationSupport.openGui(context, if (crate != null) reopen(crate) else CrateManagerGui())
    }

    private fun tile(player: Player, material: Material, name: String, lore: String, values: Map<String, Any?>): ItemStack {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(player, name, values))
            meta.lore(GuiText.lore(player, lore, values))
        }
        return item
    }

    private companion object {
        const val INFO_SLOT = 4
        const val RELOAD_SLOT = 11
        const val OVERWRITE_SLOT = 15
        const val INFO_NAME = MessageKeys.GUI_EDITOR_CONFLICT_INFO_NAME
        const val INFO_LORE = MessageKeys.GUI_EDITOR_CONFLICT_INFO_LORE
        const val RELOAD_NAME = MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_NAME
        const val RELOAD_LORE = MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_LORE
        const val OVERWRITE_NAME = MessageKeys.GUI_EDITOR_CONFLICT_OVERWRITE_NAME
        const val OVERWRITE_LORE = MessageKeys.GUI_EDITOR_CONFLICT_OVERWRITE_LORE
    }
}
