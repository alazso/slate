package so.alaz.slate.storage

import java.time.Instant
import java.util.UUID
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyType

interface StorageService {
    suspend fun getVirtualKeys(uuid: UUID, crateId: String): Int
    suspend fun setVirtualKeys(uuid: UUID, crateId: String, amount: Int)
    suspend fun addVirtualKeys(uuid: UUID, crateId: String, amount: Int)
    suspend fun tryConsumeVirtualKeys(uuid: UUID, crateId: String, amount: Int): Boolean

    /**
     * Takes [amount] virtual keys of [crateId] from [uuid] in one statement, leaving 0 when the balance holds fewer.
     * An [amount] of 0 or less changes nothing.
     */
    suspend fun takeVirtualKeys(uuid: UUID, crateId: String, amount: Int)

    suspend fun getPityCount(uuid: UUID, crateId: String): Int

    /**
     * Adds 1 to the pity count of [uuid] on [crateId], starting from 0 when none is stored, in one transaction that
     * changes the count relative to the stored value, and returns the new count. The count stops at [Int.MAX_VALUE].
     */
    suspend fun incrementPityCount(uuid: UUID, crateId: String): Int

    suspend fun setPityCount(uuid: UUID, crateId: String, count: Int)
    suspend fun logOpen(uuid: UUID, crateId: String, prizeId: String, prizeName: String, keyType: KeyType)

    /**
     * Adds a pending prize of [uuid] that owes [remaining] of prize [prizeId] of [crateId], or all of it when null, as
     * the prize is when the pending prize is claimed. The row holds no snapshot and no operation id, in the format of
     * rows written before pending prizes held snapshots. The plugin writes pending prizes through [addPendingSnapshot];
     * this method writes a row of the older format.
     */
    suspend fun addPendingPrize(uuid: UUID, crateId: String, prizeId: String, remaining: PendingParts?)

    /**
     * Adds a pending prize of [uuid], won from prize [prizeId] of [crateId] by the opening whose receipt is
     * [operationId], that gives what [snapshot] holds.
     */
    suspend fun addPendingSnapshot(uuid: UUID, crateId: String, prizeId: String, snapshot: PrizeSnapshot, operationId: String?)

    /** The pending prizes of [uuid], oldest first, each with the [PendingPrize.id] of its row. */
    suspend fun getPendingPrizes(uuid: UUID): List<PendingPrize>

    /**
     * Removes the pending prizes of [uuid] whose rows have the ids [ids], in one transaction that deletes each row by
     * its id and fails unless that delete removes one row. Two calls that name the same row therefore never both
     * remove it.
     *
     * @throws PendingPrizeTakenException having removed nothing, when a row is no longer stored, such as one that
     *     another claim removed
     */
    suspend fun takePendingPrizes(uuid: UUID, ids: Collection<Long>)

    /**
     * Ends a claim of [uuid] in one transaction. Each pending prize of [kept] is stored again as a new row with its
     * crate, prize, creation time, owed parts, snapshot, receipt and [PendingPrize.outcomeUnknown]. In the receipt of
     * each of [closed], the pending delivery steps become [DeliveryStepStatus.CONFIRMED], or
     * [DeliveryStepStatus.ATTEMPTED] when [ClosedOperation.unknown] is true, and a step records the claim. The receipt is
     * then [OpenOperationState.DELIVERED] when every delivery step is confirmed, and
     * [OpenOperationState.RECOVERABLE] otherwise, as an opening leaves a receipt with a failed or attempted step. A
     * receipt that is not stored is left out.
     */
    suspend fun settleClaim(uuid: UUID, kept: List<PendingPrize>, closed: List<ClosedOperation>)
    suspend fun getCooldown(uuid: UUID, crateId: String): Instant?
    suspend fun setCooldown(uuid: UUID, crateId: String, at: Instant)
    suspend fun countOpens(uuid: UUID, crateId: String): Int

    /**
     * Writes the receipt [create] with its first step in one transaction. When [debitVirtualKeys] is true, the same
     * transaction first takes [OpenOperationCreate.keysDebited] virtual keys of the crate from the player with one
     * conditional update, and writes nothing and returns null when the balance holds fewer. A debit therefore never
     * commits without its receipt. Throws, having written nothing, when a receipt with the same request id exists.
     */
    suspend fun recordOpenOperation(create: OpenOperationCreate, debitVirtualKeys: Boolean): OpenOperation?

    /** The receipt with the request id [requestId] of [uuid] on [crateId], or null when there is none. */
    suspend fun findOpenOperationByRequest(requestId: String, uuid: UUID, crateId: String): OpenOperation?
    suspend fun updateOpenOperation(
        operationId: String,
        state: OpenOperationState,
        prizeId: String? = null,
        errorMessage: String? = null,
    ): OpenOperation

    /**
     * Sets the fields of [update] that are not null on the receipt [operationId] in one statement.
     *
     * @throws NoSuchElementException if no receipt has [operationId]
     */
    suspend fun updateOpenReceipt(operationId: String, update: OpenReceiptUpdate): OpenOperation

    suspend fun appendOpenOperationStep(operationId: String, state: OpenOperationState, message: String? = null)
    suspend fun listRecentOpenOperations(limit: Int): List<OpenOperation>
    suspend fun listOpenHistory(uuid: UUID, limit: Int): List<OpenHistoryEntry>
    suspend fun getLatestOpen(crateId: String): GlobalOpenHistoryEntry?
    suspend fun getLatestOpen(uuid: UUID, crateId: String): OpenHistoryEntry?
    suspend fun countTotalOpens(uuid: UUID): Int
    suspend fun countTotalOpens(crateId: String): Int
    suspend fun listRecentWinners(crateId: String, limit: Int): List<GlobalOpenHistoryEntry>
    suspend fun upsertCrateAnchor(crateId: String, worldKey: String, x: Int, y: Int, z: Int)
    suspend fun getCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): CrateAnchor?
    suspend fun removeCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): Boolean
    suspend fun listCrateAnchors(): List<CrateAnchor>
    suspend fun initialize()
    suspend fun shutdown()
}

/**
 * A receipt [operationId] whose pending prize a claim gave in full. [unknown] is true when this claim or an earlier one
 * gave part of it with an unknown outcome, such as a command that threw, which is not given again.
 */
data class ClosedOperation(val operationId: String, val unknown: Boolean = false)

/** A pending prize row [id] that a claim was to remove is no longer stored. */
class PendingPrizeTakenException(val id: Long) : IllegalStateException("Pending prize $id is no longer stored")
