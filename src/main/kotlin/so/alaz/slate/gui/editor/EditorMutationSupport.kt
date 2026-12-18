package so.alaz.slate.gui.editor

import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.gui.GuiSounds

/**
 * Shared utilities for crate editor mutation flows.
 *
 * Each mutation support (general/cost/eligibility/animation) calls into this object to load the
 * editable YAML, apply changes, persist, reload the crate, and surface success/failure feedback.
 */
internal object EditorMutationSupport {

    inline fun applyMutation(
        player: Player,
        crateId: String,
        successHotbarKey: String? = null,
        successPlaceholders: Map<String, Any?> = emptyMap(),
        block: (file: java.io.File, yaml: org.bukkit.configuration.file.YamlConfiguration) -> MutationDecision,
    ): Boolean {
        val editable = EditorCrateAccess.loadForEdit(crateId)
        if (editable == null) {
            GuiSounds.denied(player)
            CommandMessages.raw(player, "<red>Crate file for {crate} could not be loaded.</red>", mapOf("crate" to crateId), withPrefix = true)
            return false
        }
        val mutability = EditorCrateAccess.mutability(editable.crate)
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
        val result: ProbabilityCommandSupport.SaveReloadResult =
            EditorCrateAccess.saveAndReload(editable.file, editable.yaml)
        if (!result.success) {
            GuiSounds.denied(player)
            CommandMessages.raw(player, "<red>{error}</red>", mapOf("error" to (result.message ?: "Save failed.")), withPrefix = true)
            return false
        }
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
