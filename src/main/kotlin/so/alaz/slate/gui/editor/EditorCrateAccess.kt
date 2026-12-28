package so.alaz.slate.gui.editor

import java.io.File
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEdit
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.ReloadFileStatus
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.MessageKeys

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

    /**
     * Reads the crate file of the crate [crateId] in effect again from disk through the crate writer, which puts a
     * change made to the file outside Slate in effect, and returns whether the file is in effect afterwards. When it
     * is not, [player] is told why, as [reportReloaded] tells it. False with nothing told when Slate is not enabled or
     * no such crate is in effect.
     */
    suspend fun reloadFromDisk(player: Player, crateId: String): Boolean {
        val writer = SlateAPI.crateWriter() ?: return false
        val file = File(SlateAPI.crateManager()?.filePath(crateId) ?: return false)
        return reportReloaded(player, crateId, file, writer.reload(listOf(file)))
    }

    /**
     * Whether [summary], a reload that wrote nothing, put [file], the crate file of [crateId], in effect. When it did
     * not, tells [player] that the file did not load and why, through
     * [MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_FAILED].
     */
    fun reportReloaded(player: Player, crateId: String, file: File, summary: ReloadSummary): Boolean {
        val outcome = summary.fileOutcomes[file.path]
        if (outcome?.status == ReloadFileStatus.UPDATED) return true
        val reason = outcome?.details ?: outcome?.status?.name?.lowercase() ?: "the reload did not read it"
        CommandMessages.chat(
            player,
            MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_FAILED,
            mapOf("crate" to crateId, "file" to ProbabilityCommandSupport.displayName(file), "reason" to reason),
        )
        return false
    }

    /** Whether [crate] may be changed, as [ProbabilityCommandSupport.mutability] decides. */
    fun mutability(crate: CrateDefinition, changesState: Boolean = false): ProbabilityCommandSupport.MutabilityDecision =
        ProbabilityCommandSupport.mutability(crate, changesState = changesState)
}
