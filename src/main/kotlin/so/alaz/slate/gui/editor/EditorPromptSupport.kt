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
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiText
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.gui.TextRequest

/**
 * Asks editor players for text and numbers through Taffy's [Prompts]: in a dialog, or in chat for Bedrock players and
 * on a server without a usable Dialog API. Asking closes the inventory the player has open. An ask made from a click
 * through [prompt], [promptLines] or [promptValue] has [GuiService] open the menu of that click again once the click
 * is handled, whether the ask was answered, cancelled or timed out, so the menu keeps its tab, page and unsaved draft.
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
     * Asks the clicking player the message under the key [question], with [values], through the prompts of the enabled
     * Slate, as [ask] does, with [initial] as the text the answer starts from: the value the answer replaces, or empty
     * when it replaces none. An [initial] longer than [Prompts.MAX_LENGTH], which a dialog's field would show cut
     * short and an answer cannot hold, is not shown: the answer starts empty, and the player is told
     * [MessageKeys.GUI_ASK_VALUE_TOO_LONG] first. Marks the session of [context] so that [GuiService] opens its menu
     * again once the click is handled. Tells the player and gives null, asking nothing, when Slate is not enabled.
     */
    suspend fun prompt(
        context: GuiClickContext,
        question: String,
        values: Map<String, Any?> = emptyMap(),
        initial: String = "",
        refusal: (String) -> Component? = { null },
    ): String? = startAsk(context, question, values, initial.takeIf { it.length <= Prompts.MAX_LENGTH }, refusal) {
        CommandMessages.chat(context.player, MessageKeys.GUI_ASK_VALUE_TOO_LONG, mapOf("max" to Prompts.MAX_LENGTH))
    }

    /**
     * Asks as [prompt] does for several lines, read from the answer by [EditorLines.parse], with [lines] as the lines
     * the answer replaces. The answer starts from [lines] as [EditorLines.join] writes them when that reads back to the
     * same lines, and otherwise starts empty, the player told [MessageKeys.GUI_ASK_LINES_NOT_SHOWN] first. Gives the
     * lines read from the answer taken, or null when the ask ended without one.
     */
    suspend fun promptLines(
        context: GuiClickContext,
        question: String,
        lines: List<String>,
        values: Map<String, Any?> = emptyMap(),
    ): List<String>? {
        val joined = EditorLines.join(lines)
        val answer = if (joined == null) {
            startAsk(context, question, values, null, { null }) {
                CommandMessages.chat(context.player, MessageKeys.GUI_ASK_LINES_NOT_SHOWN)
            }
        } else {
            prompt(context, question, values, joined)
        }
        return answer?.let(EditorLines::parse)
    }

    /**
     * Asks as [prompt] does for a value [parse] reads from the answer. An answer [parse] reads as null is refused with
     * the message under the key [invalid], and a value [check] gives a message key for is refused with that message,
     * each rendered with [values]. Gives the value read from the answer taken, or null when the ask ended without one.
     */
    suspend fun <T : Any> promptValue(
        context: GuiClickContext,
        question: String,
        invalid: String,
        values: Map<String, Any?> = emptyMap(),
        initial: String = "",
        check: (T) -> String? = { null },
        parse: (String) -> T?,
    ): T? {
        val answer = prompt(context, question, values, initial) { text ->
            val value = parse(text)
            if (value == null) reason(invalid, values) else check(value)?.let { reason(it, values) }
        } ?: return null
        return parse(answer)
    }

    /**
     * Asks as [prompt] does with [initial] as the text the answer starts from, or, when [initial] is null, with an
     * empty answer after [unshown] tells the player why.
     */
    private suspend fun startAsk(
        context: GuiClickContext,
        question: String,
        values: Map<String, Any?>,
        initial: String?,
        refusal: (String) -> Component?,
        unshown: () -> Unit,
    ): String? {
        val prompts = SlateAPI.plugin()?.prompts
        if (prompts == null) {
            CommandMessages.raw(context.player, "<red>Slate is not initialized.</red>", withPrefix = true)
            return null
        }
        context.session.reopenRequested = true
        if (initial == null) unshown()
        return ask(prompts, context.player, GuiText.component(question, values), initial.orEmpty(), refusal)
    }

    /** The reason a refusal gives: the message under [key], with [values] filled in. */
    fun reason(key: String, values: Map<String, Any?> = emptyMap()): Component = GuiText.component(key, values)
}
