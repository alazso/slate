package so.alaz.slate.storage

import java.util.UUID
import so.alaz.slate.key.KeyType

/**
 * A give of [amount] keys of [keyType] of the crate [crateId] to the player [uuid] that a store ran with the transaction
 * id [transactionId]. [StorageService.recordKeyDelivery] records one delivery per transaction id, player and crate.
 */
data class KeyDelivery(
    val transactionId: String,
    val uuid: UUID,
    val crateId: String,
    val amount: Int,
    val keyType: KeyType,
) {
    init {
        require(isValidTransactionId(transactionId)) {
            "a transaction id is 1 to $MAX_TRANSACTION_ID_LENGTH characters with no whitespace"
        }
    }

    companion object {
        /** The longest transaction id `key_deliveries.transaction_id` holds. */
        const val MAX_TRANSACTION_ID_LENGTH = 128

        /** Whether [id] is 1 to [MAX_TRANSACTION_ID_LENGTH] characters, none of them whitespace or a control character. */
        fun isValidTransactionId(id: String): Boolean =
            id.length in 1..MAX_TRANSACTION_ID_LENGTH && id.none { it.isWhitespace() || it.isISOControl() }
    }
}
