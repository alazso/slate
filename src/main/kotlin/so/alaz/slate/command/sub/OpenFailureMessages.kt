package so.alaz.slate.command.sub

import net.kyori.adventure.text.Component
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpeningResult

/** The reason an opening failed, rendered for no viewer, to be supplied as a value of another message. */
internal object OpenFailureMessages {
    fun reason(failure: OpeningResult.Failure): Component {
        val placeholders = mapOf(
            "required" to failure.requiredKeys.orEmptyAmount(),
            "available" to failure.availableKeys.orEmptyAmount(),
        )
        val key = failure.reason.messageKey()
        return SlateAPI.messages()?.render(key, placeholders) ?: Component.text(failure.fallbackText())
    }

    fun reason(reason: FailureReason): Component {
        val key = reason.messageKey()
        return SlateAPI.messages()?.render(key) ?: Component.text(reason.fallbackText())
    }

    fun stoppedSuffix(failure: OpeningResult.Failure): Component = suffix(reason(failure))

    fun stoppedSuffix(reason: FailureReason): Component = suffix(reason(reason))

    private fun suffix(reason: Component): Component =
        SlateAPI.messages()?.render(MessageKeys.OPEN_STOPPED_SUFFIX, mapOf("reason" to reason))
            ?: Component.text(" - Stopped: ").append(reason)

    private fun FailureReason.messageKey(): String = when (this) {
        FailureReason.NO_KEY -> MessageKeys.OPEN_FAILED_REASON_NO_KEY
        FailureReason.INSUFFICIENT_KEYS -> MessageKeys.OPEN_FAILED_REASON_INSUFFICIENT_KEYS
        FailureReason.ON_COOLDOWN -> MessageKeys.OPEN_FAILED_REASON_ON_COOLDOWN
        FailureReason.MAX_PULLS_REACHED -> MessageKeys.OPEN_FAILED_REASON_MAX_PULLS_REACHED
        FailureReason.NOT_ALLOWED_WORLD -> MessageKeys.OPEN_FAILED_REASON_NOT_ALLOWED_WORLD
        FailureReason.CRATE_DISABLED -> MessageKeys.OPEN_FAILED_REASON_CRATE_DISABLED
        FailureReason.CRATE_ARCHIVED -> MessageKeys.OPEN_FAILED_REASON_CRATE_ARCHIVED
        FailureReason.CRATE_OUT_OF_SEASON -> MessageKeys.OPEN_FAILED_REASON_CRATE_OUT_OF_SEASON
        FailureReason.MISSING_PERMISSION -> MessageKeys.OPEN_FAILED_REASON_MISSING_PERMISSION
        FailureReason.REGION_RESTRICTED -> MessageKeys.OPEN_FAILED_REASON_REGION_RESTRICTED
        FailureReason.WORLDGUARD_UNAVAILABLE -> MessageKeys.OPEN_FAILED_REASON_WORLDGUARD_UNAVAILABLE
        FailureReason.INSUFFICIENT_CURRENCY -> MessageKeys.OPEN_FAILED_REASON_INSUFFICIENT_CURRENCY
        FailureReason.CANCELLED_BY_EVENT -> MessageKeys.OPEN_FAILED_REASON_CANCELLED_BY_EVENT
        FailureReason.DELIVERY_FAILED -> MessageKeys.OPEN_FAILED_REASON_DELIVERY_FAILED
        FailureReason.DELIVERY_INCOMPLETE -> MessageKeys.OPEN_FAILED_REASON_DELIVERY_INCOMPLETE
        FailureReason.PLAYER_UNAVAILABLE -> MessageKeys.OPEN_FAILED_REASON_PLAYER_UNAVAILABLE
        FailureReason.PAYMENT_FAILED -> MessageKeys.OPEN_FAILED_REASON_PAYMENT_FAILED
        FailureReason.ALREADY_OPENING -> MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING
    }

    private fun FailureReason.fallbackText(): String = when (this) {
        FailureReason.NO_KEY -> "You need the correct key for this crate."
        FailureReason.INSUFFICIENT_KEYS -> "This crate requires more keys than you have."
        FailureReason.ON_COOLDOWN -> "This crate is still on cooldown."
        FailureReason.MAX_PULLS_REACHED -> "You have reached the open limit for this crate."
        FailureReason.NOT_ALLOWED_WORLD -> "You can't open this crate in this world."
        FailureReason.CRATE_DISABLED -> "This crate is currently disabled."
        FailureReason.CRATE_ARCHIVED -> "This crate is archived and cannot be opened."
        FailureReason.CRATE_OUT_OF_SEASON -> "This crate is currently out of season."
        FailureReason.MISSING_PERMISSION -> "You are missing permission to open this crate."
        FailureReason.REGION_RESTRICTED -> "You can't open this crate in this region."
        FailureReason.WORLDGUARD_UNAVAILABLE -> "Region checks are enabled but WorldGuard is unavailable."
        FailureReason.INSUFFICIENT_CURRENCY -> "You don't have enough currency for this crate."
        FailureReason.CANCELLED_BY_EVENT -> "The crate opening was cancelled."
        FailureReason.DELIVERY_FAILED -> "The reward could not be delivered. It has been queued for recovery."
        FailureReason.DELIVERY_INCOMPLETE -> "Part of the reward may not have been delivered. Staff have been told."
        FailureReason.PLAYER_UNAVAILABLE -> "The player is no longer available."
        FailureReason.PAYMENT_FAILED -> "The payment for this crate did not go through, so it was not opened. Staff have been told if anything was taken."
        FailureReason.ALREADY_OPENING -> "You are already opening this crate. Wait for it to finish."
    }

    private fun OpeningResult.Failure.fallbackText(): String =
        if (reason == FailureReason.INSUFFICIENT_KEYS && requiredKeys != null && availableKeys != null) {
            "This crate requires $requiredKeys key(s), but you only have $availableKeys."
        } else {
            reason.fallbackText()
        }

    private fun Int?.orEmptyAmount(): String = this?.toString() ?: "0"
}
