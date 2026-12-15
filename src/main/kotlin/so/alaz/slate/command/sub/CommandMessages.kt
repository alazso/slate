package so.alaz.slate.command.sub

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpeningResult

/** Sends command feedback through the [SlateMessages] of the enabled Slate, with values supplied as it describes. */
internal object CommandMessages {
    fun chat(
        sender: CommandSender,
        key: String,
        placeholders: Map<String, Any?> = emptyMap(),
    ) {
        val messages = SlateAPI.messages()
        if (messages == null) {
            sender.sendMessage(NOT_INITIALIZED)
            return
        }
        messages.send(sender, key, placeholders)
    }

    fun notInitialized(sender: CommandSender) {
        chat(sender, MessageKeys.COMMON_NOT_INITIALIZED)
    }

    /** Sends [template], MiniMessage written in Slate's code, with [placeholders] filled in. */
    fun raw(
        sender: CommandSender,
        template: String,
        placeholders: Map<String, Any?> = emptyMap(),
        withPrefix: Boolean = false,
    ) {
        val messages = SlateAPI.messages()
        if (messages == null) {
            sender.sendMessage(NOT_INITIALIZED)
            return
        }
        messages.sendTemplate(sender, template, placeholders, withPrefix)
    }

    fun openFailureReason(reason: FailureReason): Component =
        OpenFailureMessages.reason(reason)

    fun openFailureReason(failure: OpeningResult.Failure): Component =
        OpenFailureMessages.reason(failure)

    fun openStoppedSuffix(reason: FailureReason): Component =
        OpenFailureMessages.stoppedSuffix(reason)

    fun openStoppedSuffix(failure: OpeningResult.Failure): Component =
        OpenFailureMessages.stoppedSuffix(failure)

    fun dispatchForSender(
        sender: CommandSender,
        block: () -> Unit,
    ) {
        val scheduler = SlateAPI.scheduler()
        if (scheduler == null) {
            block()
            return
        }
        val player = sender as? Player
        if (player != null) {
            scheduler.entity(player, block)
            return
        }
        scheduler.global(block)
    }

    private val NOT_INITIALIZED: Component = Component.text("Slate is not initialized.", NamedTextColor.RED)
}
