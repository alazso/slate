package so.alaz.slate.storage

import java.time.Instant
import java.util.UUID

/**
 * A give of [amount] physical keys of the crate [crateId] to the player [uuid], named [playerName], queued until the
 * player is online. [silent] gives keep the player's message out. [transactionId] is the store transaction of the give,
 * or null. [id] is the id of its row, and 0 on a give not stored yet. [heldBy] is the server id of the delivery that
 * holds the row and [heldSince] when it took it, both null on a row no delivery holds.
 */
data class QueuedKeyGive(
    val uuid: UUID,
    val playerName: String,
    val crateId: String,
    val amount: Int,
    val silent: Boolean,
    val transactionId: String? = null,
    val createdAt: Instant = Instant.EPOCH,
    val id: Long = 0,
    val heldBy: String? = null,
    val heldSince: Instant? = null,
) {
    companion object {
        /** The longest player name `queued_key_gives.player_name` holds. */
        const val MAX_PLAYER_NAME_LENGTH = 64
    }
}

/**
 * The store delivery [delivery] of physical keys, queued as [give] with [record] written for `/slate audit`, or none when
 * null. A [held] give is stored held by the delivery that queues it, which gives its keys at once.
 */
data class QueuedDelivery(
    val delivery: KeyDelivery,
    val give: QueuedKeyGive,
    val held: Boolean,
    val record: KeyGiveRecord? = null,
)
