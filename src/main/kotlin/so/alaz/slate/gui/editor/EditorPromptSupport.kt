package so.alaz.slate.gui.editor

import java.time.Duration
import kotlin.coroutines.resume
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import net.kyori.adventure.text.Component
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.message.SlateText
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.gui.TextRequest

/**
 * Asks editor players for text and numbers through Taffy's [Prompts]: in a dialog, or in chat for Bedrock players and
 * on a server without a usable Dialog API. Asking closes the inventory the player has open, and an ask that ends opens
 * no menu.
 */
internal object EditorPromptSupport {
    /** How long past [Prompts.TIMEOUT] [ask] waits for an ask to end before it gives the ask up. */
    private val GRACE: Duration = Duration.ofSeconds(10)

    /**
     * Asks [player] [question] through [prompts], on the player's entity thread on the next tick, with [initial] as the
     * text a dialog's field starts with, and suspends until the ask ends. [refusal] judges each answer on the player's
     * entity thread: null takes it, and a reason refuses it, asks again with the reason shown and keeps the ask waiting
     * until its deadline, [Prompts.TIMEOUT] after it was asked.
     *
     * Gives the answer taken, stripped of surrounding whitespace, or null when the ask ended without one: it was
     * cancelled, timed out, replaced by a newer ask, ended by the player leaving or by [Prompts.shutdown], or was never
     * asked because the player's entity thread took no task, which is given up [GRACE] after [Prompts.TIMEOUT].
     */
    suspend fun ask(
        prompts: Prompts,
        player: Player,
        question: Component,
        initial: String,
        refusal: (String) -> Component?,
    ): String? = withTimeoutOrNull(Prompts.TIMEOUT.plus(GRACE).toKotlinDuration()) {
        suspendCancellableCoroutine { continuation ->
            val request = TextRequest(
                question,
                initial,
                { answer -> refusal(answer) },
                { answer -> continuation.resume(answer) },
                { continuation.resume(null) },
            )
            prompts.askLater(player, request)
        }
    }

    /**
     * Asks the clicking player [question], MiniMessage written in Slate's code, through the prompts of the enabled
     * Slate, as [ask] does. Tells the player and gives null when Slate is not enabled.
     */
    suspend fun prompt(
        context: GuiClickContext,
        question: String,
        initial: String = "",
        refusal: (String) -> Component? = { null },
    ): String? {
        val prompts = SlateAPI.plugin()?.prompts
        if (prompts == null) {
            CommandMessages.raw(context.player, "<red>Slate is not initialized.</red>", withPrefix = true)
            return null
        }
        return ask(prompts, context.player, SlateText.code(question), initial, refusal)
    }

    /**
     * Asks as [prompt] does for a value [parse] reads from the answer. An answer [parse] reads as null is refused with
     * [invalid], and a value [check] gives a reason for is refused with that reason, each MiniMessage written in
     * Slate's code. Gives the value read from the answer taken, or null when the ask ended without one.
     */
    suspend fun <T : Any> promptValue(
        context: GuiClickContext,
        question: String,
        invalid: String,
        initial: String = "",
        check: (T) -> String? = { null },
        parse: (String) -> T?,
    ): T? {
        val answer = prompt(context, question, initial) { text ->
            val value = parse(text)
            if (value == null) reason(invalid) else check(value)?.let { reason(it) }
        } ?: return null
        return parse(answer)
    }

    /** The reason a refusal gives: [template], MiniMessage written in Slate's code, with [values] filled in. */
    fun reason(template: String, values: Map<String, Any?> = emptyMap()): Component = SlateText.code(template, values)
}
