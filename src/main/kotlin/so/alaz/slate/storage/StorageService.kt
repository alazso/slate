package so.alaz.slate.storage

import java.time.Instant
import java.util.UUID
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.crate.anchor.CrateAnchorRemoval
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

    /**
     * Writes [give] as a key give `/slate audit` lists, with the time of the call as [KeyGiveRecord.createdAt], in one
     * transaction that also adds its [KeyGiveRecord.virtual] virtual keys to the player's balance of its crate, held at
     * most [Int.MAX_VALUE]. Its player name is cut to [KeyGiveRecord.MAX_PLAYER_NAME_LENGTH] characters, its world
     * name to [KeyGiveRecord.MAX_WORLD_LENGTH], and its [KeyGiveRecord.id] is ignored.
     */
    suspend fun recordKeyGive(give: KeyGiveRecord)

    /**
     * The key gives [filter] matches, all but its [ReceiptFilter.states], which a key give does not have, newest first
     * by [KeyGiveRecord.createdAt], skipping the first [offset] and up to [limit] of them, with how many it matches,
     * read in one transaction.
     */
    suspend fun listKeyGives(filter: ReceiptFilter, offset: Int, limit: Int): KeyGivePage

    /**
     * Records [delivery] under its transaction id, player and crate in one transaction that, when [creditVirtualKeys]
     * is true, also adds [KeyDelivery.amount] virtual keys of the crate to the player's balance, held at most
     * [Int.MAX_VALUE], and writes [give], when not null, as [recordKeyGive] does without crediting its virtual keys.
     * Returns true when this call recorded the delivery, and false, having changed nothing, when a delivery with the
     * same transaction id, player and crate is recorded, also by another server sharing the database. Of concurrent
     * calls for one delivery, at most one returns true.
     */
    suspend fun recordKeyDelivery(delivery: KeyDelivery, creditVirtualKeys: Boolean, give: KeyGiveRecord? = null): Boolean

    /**
     * Records each of [deliveries] as [recordKeyDelivery] does, all in one transaction, and returns those this call
     * recorded. Each record is inserted with its own statement, since its count tells whether this call recorded it.
     * When [creditVirtualKeys] is true, the same transaction adds the [KeyDelivery.amount] of each recorded delivery to
     * its player's virtual keys of its crate, held at most [Int.MAX_VALUE], through batched statements. The same
     * transaction writes each of [gives] whose transaction id, player and crate are those of a delivery this call
     * recorded, as [recordKeyGive] does without crediting its virtual keys. Of concurrent calls, also from other servers
     * sharing the database, each delivery is recorded by at most one.
     */
    suspend fun recordKeyDeliveries(
        deliveries: List<KeyDelivery>,
        creditVirtualKeys: Boolean,
        gives: List<KeyGiveRecord> = emptyList(),
    ): List<KeyDelivery>

    /**
     * Adds [amount] virtual keys of [crateId] to each player of [uuids], held at most [Int.MAX_VALUE], in one
     * transaction through batched statements, which also writes each of [gives] as [recordKeyGive] does without
     * crediting its virtual keys. An empty [uuids] or an [amount] of 0 or less changes nothing and writes no give.
     */
    suspend fun addVirtualKeysToEach(uuids: Collection<UUID>, crateId: String, amount: Int, gives: List<KeyGiveRecord> = emptyList())

    /**
     * Removes the record of the delivery with [transactionId] to [uuid] of [crateId] that [recordKeyDelivery] wrote,
     * so the delivery can run again, and credits or takes no key. Returns whether a record was removed.
     */
    suspend fun removeKeyDelivery(transactionId: String, uuid: UUID, crateId: String): Boolean

    /**
     * Stores [give] as a queued give held by no delivery, with the time of the call as [QueuedKeyGive.createdAt], its
     * player name cut to [QueuedKeyGive.MAX_PLAYER_NAME_LENGTH] characters and its [QueuedKeyGive.id],
     * [QueuedKeyGive.heldBy] and [QueuedKeyGive.heldSince] ignored. With [delivery], the same transaction first records
     * it as [recordKeyDelivery] does without crediting virtual keys, and stores nothing when it is already recorded.
     * When [give] is stored and [record] is not null, the same transaction writes [record] as [recordKeyGive] does
     * without crediting its virtual keys. Returns whether [give] was stored.
     */
    suspend fun queueKeyGive(give: QueuedKeyGive, delivery: KeyDelivery? = null, record: KeyGiveRecord? = null): Boolean

    /**
     * Records the delivery of each of [queued] as [recordKeyDelivery] does without crediting virtual keys, and stores
     * the queued give of each delivery this call recorded, with the time of the call as [QueuedKeyGive.createdAt] and
     * its player name cut to [QueuedKeyGive.MAX_PLAYER_NAME_LENGTH] characters, all in one transaction. A give with
     * [QueuedDelivery.held] is stored held by the delivery [claimId] of the server [serverId], as [takeQueuedKeyGives]
     * leaves a row it took, and every other give is held by no delivery. The same transaction writes the
     * [QueuedDelivery.record] of each delivery it recorded, as [recordKeyGive] does without crediting its virtual
     * keys. Returns the stored gives, each with its [QueuedKeyGive.id], [QueuedKeyGive.heldBy] and
     * [QueuedKeyGive.heldSince]. Of concurrent calls, also from other servers sharing the database, each delivery is
     * recorded by at most one.
     */
    suspend fun queueKeyDeliveries(queued: List<QueuedDelivery>, claimId: String, serverId: String): List<QueuedKeyGive>

    /**
     * Removes the queued give row [id] held by the delivery [claimId] and the record of [delivery] that
     * [queueKeyDeliveries] wrote, in one transaction, so the delivery can run again. Returns false, having changed
     * nothing, when [claimId] does not hold the row.
     */
    suspend fun cancelKeyDelivery(id: Long, claimId: String, delivery: KeyDelivery): Boolean

    /** Whether a queued give of [uuid] is held by no delivery. */
    suspend fun hasQueuedKeyGives(uuid: UUID): Boolean

    /**
     * Takes every queued give of [uuid] that no delivery holds for the delivery [claimId] of the server [serverId], in
     * one transaction, and returns them oldest first. Of concurrent calls, also from other servers sharing the
     * database, each row is taken by one.
     */
    suspend fun takeQueuedKeyGives(uuid: UUID, claimId: String, serverId: String): List<QueuedKeyGive>

    /**
     * Removes the queued give row [id] held by the delivery [claimId] and adds [virtualKeys] virtual keys of its crate
     * to its player, held at most [Int.MAX_VALUE], in one transaction, which also writes [record], when not null, as
     * [recordKeyGive] does without crediting its virtual keys. Returns false, having changed nothing, when [claimId]
     * does not hold the row.
     */
    suspend fun settleQueuedKeyGive(id: Long, claimId: String, virtualKeys: Int, record: KeyGiveRecord? = null): Boolean

    /**
     * Gives the queued give row [id] held by the delivery [claimId] back to no delivery, so the next delivery of its
     * player takes it, in one transaction that also writes [record], when not null, as [recordKeyGive] does without
     * crediting its virtual keys. Returns false, having changed nothing, when [claimId] does not hold the row.
     */
    suspend fun releaseQueuedKeyGive(id: Long, claimId: String, record: KeyGiveRecord? = null): Boolean

    /** The queued gives a delivery of any server took before [heldBefore] and still holds, newest first, up to [limit]. */
    suspend fun listHeldKeyGives(limit: Int, heldBefore: Instant): List<QueuedKeyGive>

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

    /** The pending prizes of [uuid] no claim holds, oldest first, each with the [PendingPrize.id] of its row. */
    suspend fun getPendingPrizes(uuid: UUID): List<PendingPrize>

    /**
     * Takes the pending prizes of [uuid] whose rows have the ids [ids] for the claim [claimId] of the server
     * [serverId], in one transaction that marks each row by its id as held by the claim and its server and fails
     * unless that row was held by no claim. Two calls that name the same row therefore never both take it. A taken row
     * is no longer listed by [getPendingPrizes].
     *
     * @throws PendingPrizeTakenException having taken nothing, when a row is no longer stored or another claim holds it
     */
    suspend fun takePendingPrizes(uuid: UUID, ids: Collection<Long>, claimId: String, serverId: String)

    /**
     * Records, in one transaction, that the claim [claimId] starts giving [part] of the pending prize row
     * [PendingPrize.id] of [uuid], and stores in the row what [owed] still owes before [part]: its owed parts, snapshot
     * and [PendingPrize.outcomeUnknown]. A claim calls it before each part, so the call for one part also records that
     * the parts before it ended. Startup recovery never gives back the part a stopped claim started, and gives back the
     * rest of the row.
     *
     * @throws PendingPrizeTakenException when the claim no longer holds the row, as when startup recovery released it
     */
    suspend fun startPendingClaim(uuid: UUID, claimId: String, owed: PendingPrize, part: ClaimPart)

    /**
     * Stores what the claim [claimId] of [uuid] did with the rows [taken], in one transaction, and may be called more
     * than once per claim with different rows. Each row of [taken] that the claim holds is removed, and
     * the transaction fails, having changed nothing, when one is not. Each pending prize of [kept] is stored again as
     * a new row with its crate, prize, creation time, owed parts, snapshot, receipt and [PendingPrize.outcomeUnknown].
     * In the receipt of each of [closed], the pending delivery steps become [DeliveryStepStatus.CONFIRMED], or
     * [DeliveryStepStatus.ATTEMPTED] when [ClosedOperation.unknown] is true, and a step records the claim. The receipt
     * is then [OpenOperationState.DELIVERED] when every delivery step is confirmed, and
     * [OpenOperationState.RECOVERABLE] otherwise, as an opening leaves a receipt with a failed or attempted step. A
     * receipt that is not stored is left out.
     *
     * @throws PendingPrizeTakenException when a row of [taken] is not held by the claim
     */
    suspend fun settleClaim(
        uuid: UUID,
        claimId: String,
        taken: Collection<Long>,
        kept: List<PendingPrize>,
        closed: List<ClosedOperation>,
    )

    /**
     * Ends, in one transaction, the claims that earlier runs of the server [serverId] left: the claims that
     * [takePendingPrizes] took for [serverId] and whose id does not start with [runningPrefix], the prefix of the
     * claims of the running server. Claims of another server, or taken without a server, are never ended. A pending
     * prize such a claim took and never started giving is held by no claim again. Of one it started giving, the part it
     * started last, as [startPendingClaim] recorded it, is kept in the row, marked as held by the claim `unknown`,
     * which no claim takes; what the row owed without that part is stored again as a new pending prize held by no
     * claim, with [PendingPrize.outcomeUnknown] set. A started row that does not record its part is marked unknown as
     * a whole. When the row names a receipt, a step of that receipt starting with `recovered at startup:` records each
     * pending prize given back and each part marked unknown. Returns the pending prizes so marked, with
     * [RecoveredClaim.unknown] set, and those given back.
     */
    suspend fun recoverPendingClaims(serverId: String, runningPrefix: String): List<RecoveredClaim>

    /**
     * The pending prizes staff check by hand, newest first, up to [limit]: the parts of pending prizes whose claim
     * stopped while giving them, and, when [staleBefore] is not null, the pending prizes a claim of any server took
     * before [staleBefore] and still holds, with [RecoveredClaim.heldBy] set. Startup recovery of the server that took
     * such a claim ends it; a claim whose server id is no longer in use is never ended.
     */
    suspend fun listUnknownClaims(limit: Int, staleBefore: Instant? = null): List<RecoveredClaim>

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

    /**
     * Moves the receipt [operationId] from one of the states [from] to [transition] in one transaction that first reads
     * the receipt with a lock and writes nothing when its state is not one of [from], or when it no longer holds the
     * delivery steps and amount charged of [OpenTransition.unchangedFrom]. Returns the receipt as written.
     * Virtual keys are credited through [Storage.async][so.alaz.taffy.storage.Storage.async] in that transaction, so a
     * refund that moves a receipt from a state is written at most once.
     *
     * When the commit fails and whether it was written is not known, SQLite reads the receipt back behind it on the
     * writer connection: the write counts as done when the receipt is in the state of [transition] and holds its
     * delivery steps, or, with [OpenTransition.stepStatuses], holds those statuses at their positions, and as failed
     * otherwise.
     *
     * @throws OpenOperationMovedException when the receipt is not stored, is in another state or changed since
     *     [OpenTransition.unchangedFrom] was read
     * @throws OpenOperationUnknownException on MySQL, MariaDB and PostgreSQL when whether the commit was written is not
     *     known
     */
    suspend fun advanceOpenOperation(operationId: String, from: Set<OpenOperationState>, transition: OpenTransition): OpenOperation

    /** The receipts of the server [serverId] in one of [states] last changed before [before], oldest first. */
    suspend fun listOpenOperations(states: Set<OpenOperationState>, before: Instant, serverId: String): List<OpenOperation>

    /**
     * The receipts staff check by hand, newest first, up to [limit]: those in [OpenOperationState.UNKNOWN], those not
     * in [OpenOperationState.PRIZE_SELECTED], whose delivery may still be running, with a delivery step in
     * [DeliveryStepStatus.ATTEMPTED], and those that name no server and are left in a state an opening passes through,
     * [OpenOperationState.CREATED], [OpenOperationState.KEY_CONSUMED], [OpenOperationState.CHARGING],
     * [OpenOperationState.REFUNDING] or [OpenOperationState.PRIZE_SELECTED], which startup recovery never ends. When
     * [staleBefore] is not null, it also lists the receipts of any server left in one of those states and last changed
     * before [staleBefore]. Startup recovery of the server a receipt names ends it; a receipt whose server id is no
     * longer in use is never ended.
     */
    suspend fun listUnknownOpenOperations(limit: Int, staleBefore: Instant? = null): List<OpenOperation>

    suspend fun appendOpenOperationStep(operationId: String, state: OpenOperationState, message: String? = null)
    suspend fun listRecentOpenOperations(limit: Int): List<OpenOperation>

    /**
     * The receipts [filter] matches, newest first by [OpenOperation.createdAt], skipping the first [offset] and up to
     * [limit] of them, with how many it matches and the keys they kept, read in one transaction.
     */
    suspend fun listReceipts(filter: ReceiptFilter, offset: Int, limit: Int): ReceiptPage

    /**
     * The receipt whose id is [id], or, when none is, up to [limit] receipts whose id starts with [id], newest first.
     * An empty [id] finds none.
     */
    suspend fun findReceipts(id: String, limit: Int): List<OpenOperation>

    /** The history of the receipt [operationId], oldest first, up to [limit] rows. */
    suspend fun listReceiptSteps(operationId: String, limit: Int): List<ReceiptStep>

    /**
     * The open history of [uuid], newest first, up to [limit]. [getLatestOpen] and [listRecentWinners] read the same
     * history. Each lists an opening once its delivery ended and leaves out one whose receipt is still in
     * [OpenOperationState.PRIZE_SELECTED]; [countOpens] and [countTotalOpens] count it from its selection.
     */
    suspend fun listOpenHistory(uuid: UUID, limit: Int): List<OpenHistoryEntry>

    /** The latest opening of [crateId] whose delivery ended, as [listOpenHistory] lists it. */
    suspend fun getLatestOpen(crateId: String): GlobalOpenHistoryEntry?

    /** The latest opening of [crateId] by [uuid] whose delivery ended, as [listOpenHistory] lists it. */
    suspend fun getLatestOpen(uuid: UUID, crateId: String): OpenHistoryEntry?
    suspend fun countTotalOpens(uuid: UUID): Int
    suspend fun countTotalOpens(crateId: String): Int

    /** The latest openings of [crateId] whose delivery ended, newest first, up to [limit], as [listOpenHistory] lists them. */
    suspend fun listRecentWinners(crateId: String, limit: Int): List<GlobalOpenHistoryEntry>
    suspend fun upsertCrateAnchor(crateId: String, worldKey: String, x: Int, y: Int, z: Int)
    suspend fun getCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): CrateAnchor?
    suspend fun removeCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): Boolean

    /**
     * Removes, in one transaction, every anchor of the crate [crateId] whose world key is in [worldKeys], the crate id
     * and the world key each matched letter for letter whatever the collation of the database. Gives the anchors of
     * [crateId] it removed, and those of [crateId] it kept because their world key is not in [worldKeys].
     */
    suspend fun removeCrateAnchors(crateId: String, worldKeys: Set<String>): CrateAnchorRemoval
    suspend fun listCrateAnchors(): List<CrateAnchor>
    suspend fun initialize()
    suspend fun shutdown()
}

/** The start of each receipt step that startup recovery writes. */
const val RECOVERED_STEP_PREFIX = "recovered at startup:"

/**
 * A receipt [operationId] whose pending prize a claim gave in full. [unknown] is true when this claim or an earlier one
 * gave part of it with an unknown outcome, such as a command that threw, which is not given again.
 */
data class ClosedOperation(val operationId: String, val unknown: Boolean = false)

/**
 * A pending prize of [uuid] whose claim a stopped server left: [unknown] is true when the claim had started giving it,
 * and false when startup recovery gave it back to the player's pending prizes or a claim still holds it. [heldBy] is
 * the server id of the claim that still holds it, and null otherwise.
 */
data class RecoveredClaim(val uuid: UUID, val prize: PendingPrize, val unknown: Boolean, val heldBy: String? = null)

/** A pending prize row [id] that a claim was to take, start or remove is no longer stored or held by the claim. */
class PendingPrizeTakenException(val id: Long) : IllegalStateException("Pending prize $id is no longer stored")
