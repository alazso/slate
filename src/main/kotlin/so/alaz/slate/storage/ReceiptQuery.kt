package so.alaz.slate.storage

import java.time.Instant
import java.util.UUID

/**
 * Which receipts [StorageService.listReceipts] lists. A receipt matches when it matches every field that is set: the
 * player [uuid], or, when [uuid] is null, the player name [playerName] ignoring letter case, which a receipt written
 * before Slate 0.8.0 does not record; the crate [crateId]; one of [states] when it is not empty; and an
 * [OpenOperation.createdAt] at or after [createdFrom] and before [createdBefore].
 */
data class ReceiptFilter(
    val uuid: UUID? = null,
    val playerName: String? = null,
    val crateId: String? = null,
    val states: Set<OpenOperationState> = emptySet(),
    val createdFrom: Instant? = null,
    val createdBefore: Instant? = null,
)

/**
 * One page of the receipts a [ReceiptFilter] matches: [receipts], newest first, of the [total] it matches.
 *
 * [keysKept] is the sum of the [OpenOperation.keysDebited] of every matching receipt whose keys were taken and not
 * refunded: every state but [OpenOperationState.FAILED] and [OpenOperationState.REFUNDING], whose keys were refunded
 * or are being refunded, and [OpenOperationState.CREATED] and [OpenOperationState.UNKNOWN]. [keysUnknown] is that sum
 * over the matching receipts in [OpenOperationState.CREATED] or [OpenOperationState.UNKNOWN], whose outcome is not
 * known.
 */
data class ReceiptPage(
    val receipts: List<OpenOperation>,
    val total: Int,
    val keysKept: Long,
    val keysUnknown: Long,
)

/** One row of the history of a receipt: the [state] the receipt was in and the step [message], written at [createdAt]. */
data class ReceiptStep(
    val state: String,
    val message: String?,
    val createdAt: Instant,
)
