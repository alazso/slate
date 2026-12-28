package so.alaz.slate.gui.editor

import kotlin.time.Duration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.CrateState
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.taffy.platform.Durations

/**
 * Mutations for the crate "General" tab.
 *
 * Writes through to the underlying YAML and reloads the crate via `CrateManager`.
 */
internal object GeneralMutationSupport {

    suspend fun promptName(context: GuiClickContext, crateId: String): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)
        val raw = EditorPromptSupport.prompt(context, "messages.gui.ask.general.name", initial = current?.name.orEmpty())
            ?: return false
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

    /**
     * Sets `state` to [nextState] of [crateId]. On an archived crate, which takes no other change, this sets it to
     * `active`, which restores it.
     */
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
            changesState = true,
        ) { _, yaml ->
            yaml.set("state", nextState.name.lowercase())
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptRequiredKeys(context: GuiClickContext, crateId: String): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.general.required_keys",
            MessageKeys.GUI_ASK_NUMBER_INVALID,
            initial = current?.requiredKeys?.toString().orEmpty(),
        ) {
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
        val current = EditorCrateAccess.findCrate(crateId)
        val cooldown = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.general.cooldown",
            "messages.gui.ask.general.cooldown_invalid",
            mapOf("expected" to Durations.EXPECTED),
            initial = current?.cooldown?.let(::formatCooldown).orEmpty(),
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
        val current = EditorCrateAccess.findCrate(crateId)
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.general.max_pulls",
            MessageKeys.GUI_ASK_NUMBER_INVALID,
            initial = current?.maxPulls?.toString().orEmpty(),
        ) {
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
        val current = EditorCrateAccess.findCrate(crateId)
        val raw = EditorPromptSupport.prompt(
            context,
            "messages.gui.ask.general.allowed_worlds",
            initial = current?.let { declaredWorlds(it.allowedWorlds).joinToString(", ") }.orEmpty(),
        ) ?: return false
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

    /**
     * The allowed worlds of a crate by their world names: [worlds], as [so.alaz.slate.crate.CrateManager] reads them
     * with a `minecraft:` alias for each world name, without each `minecraft:` alias of a world name [worlds] also
     * holds. A vanilla dimension is named by its world name however the file names it, so `minecraft:overworld` and
     * `minecraft:the_nether` are given as `world` and `world_nether`. Keeps the order of [worlds].
     */
    fun declaredWorlds(worlds: Set<String>): List<String> {
        val names = worlds.filterNot { ':' in it }.map { it.lowercase() }.toSet()
        return worlds.filterNot { world ->
            val lower = world.lowercase()
            lower.startsWith(MINECRAFT) && (VANILLA_ALIASES[lower] ?: lower.removePrefix(MINECRAFT)) in names
        }
    }

    private const val MINECRAFT = "minecraft:"

    /** The world name each `minecraft:` alias of a vanilla dimension stands for, as the crate parser reads it. */
    private val VANILLA_ALIASES = mapOf(
        "minecraft:overworld" to "world",
        "minecraft:the_nether" to "world_nether",
        "minecraft:the_end" to "world_the_end",
    )
}
