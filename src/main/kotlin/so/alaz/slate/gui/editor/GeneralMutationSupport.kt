package so.alaz.slate.gui.editor

import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.CrateState
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.message.OwnerText
import so.alaz.taffy.platform.Durations

/**
 * Mutations for the crate "General" tab.
 *
 * Writes through to the underlying YAML and reloads the crate via `CrateManager`.
 */
internal object GeneralMutationSupport {

    suspend fun promptName(context: GuiClickContext, crateId: String): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter new crate name.") ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.name_updated",
            successPlaceholders = mapOf("name" to OwnerText(raw)),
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
        val nextState = nextState(crate)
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
        val parsed = EditorPromptSupport.promptValue(context, "Enter required key count.", "Invalid number.") {
            it.trim().toIntOrNull()?.coerceAtLeast(1)
        } ?: return false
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
        val cooldown = EditorPromptSupport.promptValue(
            context,
            "Enter cooldown as ${Durations.EXPECTED}.",
            "Invalid duration: expected ${Durations.EXPECTED}.",
            parse = ::parseCooldown,
        ) ?: return false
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
        val parsed = EditorPromptSupport.promptValue(context, "Enter max pulls (-1 for unlimited).", "Invalid number.") {
            it.trim().toIntOrNull()
        } ?: return false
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
        val raw = EditorPromptSupport.prompt(context, "Enter comma-separated world names (blank = all).") ?: return false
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

    /**
     * Sets `left-click` to the action after the one [crateId] has, `none` and `open-preview` in turn, and removes
     * `interaction.left-click` and `left-click-preview`, which the crate would otherwise read in its place.
     */
    suspend fun cycleLeftClick(context: GuiClickContext, crateId: String): Boolean {
        val crate = EditorCrateAccess.findCrate(crateId)
        if (crate == null) {
            GuiSounds.denied(context.player)
            return false
        }
        val actions = CrateLeftClickAction.entries
        val next = actions[(crate.interaction.leftClickAction.ordinal + 1) % actions.size]
        val written = leftClickName(next)
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.general.left_click_updated",
            successPlaceholders = mapOf("action" to written),
        ) { _, yaml ->
            yaml.set("left-click", written)
            yaml.set("left-click-preview", null)
            if (yaml.contains("interaction.left-click")) {
                yaml.set("interaction.left-click", null)
                if (yaml.getConfigurationSection("interaction")?.getKeys(false)?.isEmpty() == true) {
                    yaml.set("interaction", null)
                }
            }
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    /**
     * The state the Status field gives [crate] next, in the order of [STATE_CYCLE]. [CrateState.SEASONAL] is left out
     * while the crate has no seasonal window, since a seasonal crate without one does not load.
     */
    fun nextState(crate: CrateDefinition): CrateState {
        val offered = STATE_CYCLE.filter { it != CrateState.SEASONAL || crate.lifecycle.seasonalWindows.isNotEmpty() }
        val current = offered.indexOf(crate.lifecycle.state)
        return offered[(current + 1) % offered.size]
    }

    /** The value `left-click` takes for [action]. */
    fun leftClickName(action: CrateLeftClickAction): String = action.name.lowercase().replace('_', '-')

    /** The order the Status field goes through the states in. */
    private val STATE_CYCLE = listOf(
        CrateState.ACTIVE,
        CrateState.DISABLED,
        CrateState.HIDDEN,
        CrateState.SEASONAL,
        CrateState.ARCHIVED,
    )

    fun parseCooldown(raw: String): Duration? = Durations.parseOrNull(raw)?.toKotlinDuration()

    fun formatCooldown(cooldown: Duration): String = Durations.format(cooldown.toJavaDuration())
}
