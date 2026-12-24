package so.alaz.slate.command.sub

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CratePreviewAccess
import so.alaz.slate.crate.PreviewRefusal
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpenBatchResult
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

    /**
     * Whether [sender] may preview [crate] by [CratePreviewAccess.refusal]. When it may not, or [eligibility] is null
     * because Slate is not initialized, tells [sender] why. Reads the permissions of [sender] and sends the message on
     * the calling thread, so call on the thread that owns [sender].
     */
    fun checkPreview(sender: CommandSender, crate: CrateDefinition, eligibility: CrateEligibilityService?): Boolean {
        if (eligibility == null) {
            notInitialized(sender)
            return false
        }
        when (val refusal = CratePreviewAccess.refusal(sender, crate, eligibility)) {
            null -> return true
            PreviewRefusal.Forbidden -> chat(sender, MessageKeys.PREVIEW_FORBIDDEN, mapOf("crate" to crate.id))
            is PreviewRefusal.Ineligible ->
                chat(sender, MessageKeys.OPEN_FAILED_REASON, mapOf("reason" to openFailureReason(refusal.reason)))
        }
        return false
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

    /**
     * Tells [player], on the thread that owns [player], that [result] opened nothing because an opening of the same
     * crate was running. Sends nothing for any other result.
     */
    fun reportAlreadyOpening(player: Player, result: OpenBatchResult) {
        val failure = (result as? OpenBatchResult.Executed)?.failure ?: return
        if (failure.reason != FailureReason.ALREADY_OPENING) return
        dispatchForSender(player) {
            chat(player, MessageKeys.OPEN_FAILED_REASON, mapOf("reason" to openFailureReason(failure)))
        }
    }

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
