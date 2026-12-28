package so.alaz.slate.gui.editor

import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiText
import so.alaz.slate.message.MessageKeys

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
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.duration",
            "messages.gui.ask.animation.duration_invalid",
            initial = current(crateId).durationTicks.toString(),
        ) {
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
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.tick_interval",
            "messages.gui.ask.animation.tick_interval_invalid",
            initial = current(crateId).tickInterval.toString(),
        ) {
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
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.decoys",
            "messages.gui.ask.animation.decoys_invalid",
            initial = current(crateId).decoyCount.toString(),
        ) {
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
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.spin_speed",
            MessageKeys.GUI_ASK_NUMBER_INVALID,
            initial = current(crateId).spinSpeedMultiplier.toString(),
        ) {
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
        val animation = current(crateId)
        val raw = EditorPromptSupport.prompt(
            context,
            which.soundKey,
            initial = (if (which == SoundField.TICK) animation.soundTick else animation.soundReveal).orEmpty(),
        ) { text ->
            if (isSound(text)) {
                null
            } else {
                EditorPromptSupport.reason("messages.gui.ask.animation.sound_invalid", mapOf("sound" to text))
            }
        } ?: return false
        val trimmed = raw.trim()
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.sound",
            successPlaceholders = mapOf(
                "which" to GuiText.component(which.nameKey),
                "sound" to (trimmed.ifBlank { null } ?: GuiText.component(NO_SOUND)),
            ),
        ) { _, yaml ->
            val key = if (which == SoundField.TICK) "animation.sound-tick" else "animation.sound-reveal"
            yaml.set(key, trimmed.takeIf { it.isNotEmpty() })
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptRevealTail(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.reveal_tail",
            "messages.gui.ask.animation.reveal_tail_invalid",
            initial = current(crateId).revealTailTicks.toString(),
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
        val raw = EditorPromptSupport.prompt(
            context,
            "messages.gui.ask.animation.skip_permission",
            initial = current(crateId).skipPermission,
        ) { text ->
            when {
                text.isBlank() -> EditorPromptSupport.reason("messages.gui.ask.animation.skip_permission_blank")
                text.trim().any(Char::isWhitespace) ->
                    EditorPromptSupport.reason("messages.gui.ask.animation.skip_permission_space")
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
        val current = current(crateId)
        val shown = if (which == SoundField.TICK) current.soundTickVolume else current.soundRevealVolume
        val parsed = EditorPromptSupport.promptValue(
            context,
            which.volumeKey,
            "messages.gui.ask.animation.volume_invalid",
            initial = shown.toString(),
        ) {
            parseNumber(it)?.takeIf { volume -> volume >= 0.0 }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.volume",
            successPlaceholders = mapOf("which" to GuiText.component(which.nameKey), "volume" to parsed),
        ) { _, yaml ->
            yaml.set(if (which == SoundField.TICK) "animation.sound-tick-volume" else "animation.sound-reveal-volume", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptPitch(context: GuiClickContext, crateId: String, which: SoundField): Boolean {
        val current = current(crateId)
        val shown = if (which == SoundField.TICK) current.soundTickPitch else current.soundRevealPitch
        val parsed = EditorPromptSupport.promptValue(
            context,
            which.pitchKey,
            "messages.gui.ask.animation.pitch_invalid",
            mapOf("min" to MIN_PITCH, "max" to MAX_PITCH),
            initial = shown.toString(),
        ) {
            parseNumber(it)?.takeIf { pitch -> pitch in MIN_PITCH..MAX_PITCH }
        } ?: return false
        return EditorMutationSupport.applyMutation(
            context.player,
            crateId,
            successHotbarKey = "messages.gui.editor.animation.pitch",
            successPlaceholders = mapOf("which" to GuiText.component(which.nameKey), "pitch" to parsed),
        ) { _, yaml ->
            yaml.set(if (which == SoundField.TICK) "animation.sound-tick-pitch" else "animation.sound-reveal-pitch", parsed)
            EditorMutationSupport.MutationDecision.Apply
        }
    }

    suspend fun promptPitchRise(context: GuiClickContext, crateId: String): Boolean {
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.animation.pitch_rise",
            "messages.gui.ask.animation.pitch_rise_invalid",
            mapOf("span" to PITCH_SPAN),
            initial = current(crateId).soundTickPitchRise.toString(),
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

    /** The animation of the crate [crateId] in effect, or the default animation when it has none. */
    private fun current(crateId: String): CrateAnimationConfig =
        EditorCrateAccess.findCrate(crateId)?.animation ?: CrateAnimationConfig()

    /** The finite number [text] holds, or null. */
    private fun parseNumber(text: String): Double? = text.trim().toDoubleOrNull()?.takeIf(Double::isFinite)

    private val MIN_PITCH = CrateAnimationConfig.MIN_PITCH.toDouble()
    private val MAX_PITCH = CrateAnimationConfig.MAX_PITCH.toDouble()

    /** The most the tick sound pitch rises or falls by: the width of the pitch range. */
    private val PITCH_SPAN = MAX_PITCH - MIN_PITCH

    /** Whether [text] is blank, which clears the sound, or names a sound as [CrateAnimationConfig.isSound] reads it. */
    private fun isSound(text: String): Boolean = text.isBlank() || CrateAnimationConfig.isSound(text.trim())

    /** The message the hotbar messages of the sound fields name a cleared sound by. */
    private const val NO_SOUND = "messages.gui.editor.animation.no_sound"

    /**
     * One of the two sounds of an animation, with [nameKey] the message the hotbar messages name it by and the keys
     * of the questions about it.
     */
    enum class SoundField(val nameKey: String, val soundKey: String, val volumeKey: String, val pitchKey: String) {
        TICK(
            "messages.gui.editor.animation.sound_name.tick",
            "messages.gui.ask.animation.sound_tick",
            "messages.gui.ask.animation.tick_volume",
            "messages.gui.ask.animation.tick_pitch",
        ),
        REVEAL(
            "messages.gui.editor.animation.sound_name.reveal",
            "messages.gui.ask.animation.sound_reveal",
            "messages.gui.ask.animation.reveal_volume",
            "messages.gui.ask.animation.reveal_pitch",
        ),
    }
}
