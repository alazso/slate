package so.alaz.slate.gui.editor

import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.crate.CrateState
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.taffy.platform.Durations

/**
 * Mutations for the crate "General" tab.
 *
 * Writes through to the underlying YAML and reloads the crate via `CrateManager`.
 */
internal object GeneralMutationSupport {

    suspend fun promptName(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter new crate name.", io.messageService()) ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.name_updated",
            successPlaceholders = mapOf("name" to raw),
        ) { _, yaml ->
            yaml.set("name", raw)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun cycleState(context: GuiClickContext, crateId: String): Boolean {
        val crate = EditorCrateAccess.findCrate(crateId)
        if (crate == null) {
            GuiSounds.denied(context.player)
            return false
        }
        val states = CrateState.values()
        val nextState = states[(crate.lifecycle.state.ordinal + 1) % states.size]
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.state_updated",
            successPlaceholders = mapOf("state" to nextState.name),
        ) { _, yaml ->
            yaml.set("state", nextState.name.lowercase())
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptRequiredKeys(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter required key count.", io.messageService()) ?: return false
        val parsed = raw.trim().toIntOrNull()?.coerceAtLeast(1)
        if (parsed == null) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Invalid number.</red>", withPrefix = true)
            return false
        }
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.required_keys_updated",
            successPlaceholders = mapOf("amount" to parsed),
        ) { _, yaml ->
            yaml.set("required-keys", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptCooldown(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter cooldown as ${Durations.EXPECTED}.", io.messageService()) ?: return false
        val cooldown = parseCooldown(raw)
        if (cooldown == null) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Invalid duration: expected ${Durations.EXPECTED}.</red>", withPrefix = true)
            return false
        }
        val written = formatCooldown(cooldown)
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.cooldown_updated",
            successPlaceholders = mapOf("duration" to written),
        ) { _, yaml ->
            yaml.set("cooldown", written)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptMaxPulls(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter max pulls (-1 for unlimited).", io.messageService()) ?: return false
        val parsed = raw.trim().toIntOrNull()
        if (parsed == null) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Invalid number.</red>", withPrefix = true)
            return false
        }
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.max_pulls_updated",
            successPlaceholders = mapOf("amount" to parsed),
        ) { _, yaml ->
            yaml.set("max-pulls", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptAllowedWorlds(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter comma-separated world names (blank = all).", io.messageService()) ?: return false
        val worlds = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.allowed_worlds_updated",
            successPlaceholders = mapOf("worlds" to (worlds.joinToString().ifBlank { "all" })),
        ) { _, yaml ->
            if (worlds.isEmpty()) yaml.set("allowed-worlds", null)
            else yaml.set("allowed-worlds", worlds)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    fun parseCooldown(raw: String): Duration? = Durations.parseOrNull(raw)?.toKotlinDuration()

    fun formatCooldown(cooldown: Duration): String = Durations.format(cooldown.toJavaDuration())

    private val io = so.alaz.slate.api.SlateAPI
}
