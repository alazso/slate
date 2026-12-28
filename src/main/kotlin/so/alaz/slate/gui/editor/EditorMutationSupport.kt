package so.alaz.slate.gui.editor

import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.gui.GuiSounds

/**
 * Shared utilities for crate editor mutation flows.
 *
 * Each mutation support (general/cost/eligibility/animation) calls into this object to start an edit of the crate in
 * effect, apply changes, write them through [EditorCrateAccess.save], and surface success/failure feedback.
 */
internal object EditorMutationSupport {

    /**
     * Applies [block] to the crate file of [crateId] and writes it. [changesState] marks a mutation that changes only
     * the crate's `state`, the one mutation an archived crate takes.
     */
    suspend inline fun applyMutation(
        player: Player,
        crateId: String,
        successHotbarKey: String? = null,
        successPlaceholders: Map<String, Any?> = emptyMap(),
        changesState: Boolean = false,
        block: (file: java.io.File, yaml: org.bukkit.configuration.file.YamlConfiguration) -> MutationDecision,
    ): Boolean {
        val editable = EditorCrateAccess.edit(crateId)
        if (editable == null) {
            GuiSounds.denied(player)
            CommandMessages.raw(player, "<red>Crate file for {crate} could not be loaded.</red>", mapOf("crate" to crateId), withPrefix = true)
            return false
        }
        val mutability = EditorCrateAccess.mutability(editable.crate, changesState)
        if (!mutability.allowed) {
            GuiSounds.denied(player)
            CommandMessages.raw(player, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "Crate is immutable.")), withPrefix = true)
            return false
        }
        val decision = block(editable.file, editable.yaml)
        if (decision is MutationDecision.Abort) {
            if (decision.warningMessage != null) {
                GuiSounds.denied(player)
                CommandMessages.raw(player, "<red>{warning}</red>", mapOf("warning" to decision.warningMessage), withPrefix = true)
            }
            return false
        }
        if (!EditorCrateAccess.save(player, editable) { crate -> CrateEditorGui(crate) }) return false
        GuiSounds.success(player)
        if (successHotbarKey != null) {
            SlateAPI.messages()?.sendActionBar(player, successHotbarKey, successPlaceholders)
        }
        return true
    }

    sealed interface MutationDecision {
        data object Apply : MutationDecision
        data class Abort(val warningMessage: String? = null) : MutationDecision
    }
}
