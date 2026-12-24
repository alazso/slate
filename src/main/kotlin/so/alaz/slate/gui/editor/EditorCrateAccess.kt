package so.alaz.slate.gui.editor

import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEdit
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.SlateGui

internal object EditorCrateAccess {
    fun listCrates(): List<CrateDefinition> =
        SlateAPI.crateManager()
            ?.all()
            ?.sortedBy { it.id }
            .orEmpty()

    fun findCrate(crateId: String): CrateDefinition? =
        ProbabilityCommandSupport.requireCrate(crateId)

    /**
     * An edit of the crate [crateId] in effect, written against the bytes [shown] was loaded from when given, the
     * crate an editor shows, and against the bytes of the crate in effect otherwise. Null when no such crate is in
     * effect.
     */
    fun edit(crateId: String, shown: CrateDefinition? = null): CrateEdit? =
        SlateAPI.crateManager()?.edit(crateId, shown?.contentHash)

    /**
     * Writes [edit] through the crate writer and returns whether its file is in effect. When the file changed on
     * disk since the edit started, [player] gets an [EditorConflictGui] that reloads the file or writes the edit over
     * it, and then opens the menu [reopen] builds for the crate in effect. Every other failure is told to [player].
     */
    suspend fun save(player: Player, edit: CrateEdit, reopen: (CrateDefinition) -> SlateGui): Boolean {
        val writer = SlateAPI.crateWriter()
        if (writer == null) {
            GuiSounds.denied(player)
            CommandMessages.notInitialized(player)
            return false
        }
        val result = writer.save(edit)
        if (result is CrateWriter.Result.Conflict) {
            GuiSounds.denied(player)
            SlateAPI.guiService()?.openGui(
                player,
                EditorConflictGui(edit.crate.id, edit.file, edit.text(), result.currentRevision, reopen),
            )
            return false
        }
        if (!ProbabilityCommandSupport.reportWrite(player, result)) {
            GuiSounds.denied(player)
            return false
        }
        return true
    }

    fun mutability(crate: CrateDefinition): ProbabilityCommandSupport.MutabilityDecision =
        ProbabilityCommandSupport.mutability(crate)
}
