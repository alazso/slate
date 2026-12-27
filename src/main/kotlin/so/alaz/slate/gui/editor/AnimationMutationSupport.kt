package so.alaz.slate.gui.editor

import org.bukkit.Sound
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.gui.GuiClickContext

/**
 * Mutations for the crate "Animation" tab.
 *
 * Stored under `animation:` in the crate YAML.
 */
internal object AnimationMutationSupport {

    private val TEMPLATES = CrateAnimationConfig.TEMPLATES

    suspend fun toggleEnabled(context: GuiClickContext, crateId: String): Boolean {
        val crate = EditorCrateAccess.findCrate(crateId) ?: return false
        val current = crate.animation?.enabled ?: false
        val next = !current
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.toggled",
            successPlaceholders = mapOf("state" to if (next) "ON" else "OFF"),
        ) { _, yaml ->
            yaml.set("animation.enabled", next)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    /**
     * Sets `animation.template` to the template after the one [crateId] has, in the order of
     * [CrateAnimationConfig.TEMPLATES], or to the first of them when the crate names no template of that list.
     */
    suspend fun cycleTemplate(context: GuiClickContext, crateId: String): Boolean {
        val crate = EditorCrateAccess.findCrate(crateId) ?: return false
        val current = TEMPLATES.indexOf(crate.animation?.template ?: TEMPLATES.first())
        val next = if (current < 0) TEMPLATES.first() else TEMPLATES[(current + 1) % TEMPLATES.size]
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.template",
            successPlaceholders = mapOf("template" to next),
        ) { _, yaml ->
            yaml.set("animation.template", next)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptDurationTicks(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(context, "Enter animation duration in ticks.", "Invalid duration.") {
            it.trim().toIntOrNull()?.coerceAtLeast(1)
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.duration",
            successPlaceholders = mapOf("ticks" to parsed),
        ) { _, yaml ->
            yaml.set("animation.duration-ticks", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptTickInterval(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(context, "Enter animation tick interval.", "Invalid tick interval.") {
            it.trim().toIntOrNull()?.coerceAtLeast(1)
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.tick_interval",
            successPlaceholders = mapOf("ticks" to parsed),
        ) { _, yaml ->
            yaml.set("animation.tick-interval", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptDecoyCount(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(context, "Enter decoy count.", "Invalid decoy count.") {
            it.trim().toIntOrNull()?.coerceAtLeast(0)
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.decoys",
            successPlaceholders = mapOf("count" to parsed),
        ) { _, yaml ->
            yaml.set("animation.decoy-count", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptSpinSpeed(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(context, "Enter spin speed multiplier (e.g. 1.0, 2.5).", "Invalid number.") {
            it.trim().toDoubleOrNull()?.coerceAtLeast(0.1)
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.spin_speed",
            successPlaceholders = mapOf("speed" to parsed),
        ) { _, yaml ->
            yaml.set("animation.spin-speed-multiplier", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptSound(context: GuiClickContext, crateId: String, which: SoundField): Boolean {
        val raw = EditorPromptSupport.prompt(context, "Enter sound name (e.g. UI_BUTTON_CLICK, blank to clear).") { text ->
            if (isSound(text)) null else EditorPromptSupport.reason("Unknown sound: {sound}.", mapOf("sound" to text))
        } ?: return false
        val trimmed = raw.trim()
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.sound",
            successPlaceholders = mapOf("which" to which.label, "sound" to (trimmed.ifBlank { "none" })),
        ) { _, yaml ->
            val key = if (which == SoundField.TICK) "animation.sound-tick" else "animation.sound-reveal"
            yaml.set(key, trimmed.takeIf { it.isNotEmpty() })
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptRevealTail(context: GuiClickContext, crateId: String): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()
        val parsed = EditorPromptSupport.promptValue(
            context,
            "Enter the reveal tail in ticks, 1 or more.",
            "Enter a whole number of ticks, 1 or more.",
            initial = current.revealTailTicks.toString(),
        ) {
            it.trim().toIntOrNull()?.takeIf { ticks -> ticks >= 1 }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.reveal_tail",
            successPlaceholders = mapOf("ticks" to parsed),
        ) { _, yaml ->
            yaml.set("animation.reveal-tail-ticks", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptSkipPermission(context: GuiClickContext, crateId: String): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()
        val raw = EditorPromptSupport.prompt(
            context,
            "Enter the permission that lets a player skip the animation.",
            current.skipPermission,
        ) { text ->
            when {
                text.isBlank() -> EditorPromptSupport.reason("Enter a permission node, such as slate.animation.skip.")
                text.trim().any(Char::isWhitespace) -> EditorPromptSupport.reason("A permission node has no spaces.")
                else -> null
            }
        } ?: return false
        val permission = raw.trim()
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.skip_permission",
            successPlaceholders = mapOf("permission" to permission),
        ) { _, yaml ->
            yaml.set("animation.skip-permission", permission)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptVolume(context: GuiClickContext, crateId: String, which: SoundField): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()
        val shown = if (which == SoundField.TICK) current.soundTickVolume else current.soundRevealVolume
        val parsed = EditorPromptSupport.promptValue(
            context,
            "Enter the ${which.label} sound volume, 0 or more, such as 1.0.",
            "Enter a volume of 0 or more, such as 1.0.",
            initial = shown.toString(),
        ) {
            parseNumber(it)?.takeIf { volume -> volume >= 0.0 }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.volume",
            successPlaceholders = mapOf("which" to which.label, "volume" to parsed),
        ) { _, yaml ->
            yaml.set(if (which == SoundField.TICK) "animation.sound-tick-volume" else "animation.sound-reveal-volume", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptPitch(context: GuiClickContext, crateId: String, which: SoundField): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()
        val shown = if (which == SoundField.TICK) current.soundTickPitch else current.soundRevealPitch
        val parsed = EditorPromptSupport.promptValue(
            context,
            "Enter the ${which.label} sound pitch, from $MIN_PITCH to $MAX_PITCH.",
            "Enter a pitch from $MIN_PITCH to $MAX_PITCH, such as 1.0.",
            initial = shown.toString(),
        ) {
            parseNumber(it)?.takeIf { pitch -> pitch in MIN_PITCH..MAX_PITCH }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.pitch",
            successPlaceholders = mapOf("which" to which.label, "pitch" to parsed),
        ) { _, yaml ->
            yaml.set(if (which == SoundField.TICK) "animation.sound-tick-pitch" else "animation.sound-reveal-pitch", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptPitchRise(context: GuiClickContext, crateId: String): Boolean {
        val current = EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()
        val parsed = EditorPromptSupport.promptValue(
            context,
            "Enter the pitch the tick sound rises by over the slowdown, from -$PITCH_SPAN to $PITCH_SPAN.",
            "Enter a pitch rise from -$PITCH_SPAN to $PITCH_SPAN, such as 0.5, or 0 to keep one pitch.",
            initial = current.soundTickPitchRise.toString(),
        ) {
            parseNumber(it)?.takeIf { rise -> rise in -PITCH_SPAN..PITCH_SPAN }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.pitch_rise",
            successPlaceholders = mapOf("rise" to parsed),
        ) { _, yaml ->
            yaml.set("animation.sound-tick-pitch-rise", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    /** The finite number [text] holds, or null. */
    private fun parseNumber(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf(Double::isFinite)

    private val MIN_PITCH = CrateAnimationConfig.MIN_PITCH.toDouble()
    private val MAX_PITCH = CrateAnimationConfig.MAX_PITCH.toDouble()

    /** The most the tick sound pitch rises or falls by: the width of the pitch range. */
    private val PITCH_SPAN = MAX_PITCH - MIN_PITCH

    /** Whether [text] is blank, which clears the sound, or names a [Sound] constant. */
    private fun isSound(text: String): Boolean = text.isBlank() || runCatching { Sound.valueOf(text.trim()) }.isSuccess

    enum class SoundField(val label: String) {
        TICK("tick"),
        REVEAL("reveal"),
    }
}
