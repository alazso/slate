package so.alaz.slate.opening

import java.math.BigDecimal
import java.time.Instant
import kotlin.coroutines.cancellation.CancellationException
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.OpenTransition
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.RECOVERED_STEP_PREFIX
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.platform.Dispatcher

/**
 * Ends at startup the openings and claims that earlier runs of this server left unfinished. [economy] gives the Vault
 * economy that costs are refunded and grants paid through, on the thread it names for each player, through
 * [dispatcher].
 *
 * Only receipts and claims that name this server, by its [ServerIdentity.serverId], are ended, so a server never ends
 * the work of another server that shares the database. Receipts and claims that name no server, written before Slate
 * 0.8.0, are never ended; `/slate audit` lists the unfinished receipts among them for staff. Every receipt is ended by
 * a conditional move that is written only when the receipt is still in the state, and still holds the delivery steps
 * and amount charged, that recovery read and decided from, so a receipt is never ended twice. Each move adds a step to
 * the receipt that starts with [STEP_PREFIX].
 */
class OpenRecovery(
    private val storage: StorageService,
    private val dispatcher: Dispatcher,
    private val economy: () -> EconomyProvider? = { null },
) {
    /**
     * Ends each receipt of the server [server] last changed before [before] that an opening left unfinished, then each
     * claim of [server] whose id does not start with [ServerIdentity.claimPrefix], the claims of the running server,
     * and returns what it did. A receipt or claim whose recovery fails is logged and left for the next startup. A
     * receipt that holds no selector version holds too little to recover and becomes [OpenOperationState.UNKNOWN].
     * Otherwise a receipt in:
     * - [OpenOperationState.CREATED], written before its physical key removal, which is not recorded as done or as
     *   not done, becomes [OpenOperationState.UNKNOWN], since whether the key was removed is not known, and nothing is
     *   refunded;
     * - [OpenOperationState.KEY_CONSUMED], which stopped before its prize was selected, has its keys refunded as
     *   virtual keys of the crate, physical keys included, and its charged cost deposited back, and becomes
     *   [OpenOperationState.FAILED];
     * - [OpenOperationState.CHARGING], whose withdraw started and is not recorded as done, has its keys refunded and
     *   becomes [OpenOperationState.UNKNOWN], since the withdraw may have moved money;
     * - [OpenOperationState.REFUNDING], whose refund of money or physical keys started, becomes
     *   [OpenOperationState.UNKNOWN];
     * - [OpenOperationState.PRIZE_SELECTED] keeps pending, in one transaction with its new state, each item, the
     *   messages, the broadcast and each reward command whose delivery is planned or pending, from what the prize gave when it was
     *   selected, and then pays each planned currency grant. A step that started without an outcome stays
     *   [DeliveryStepStatus.ATTEMPTED] and is never run again. The receipt becomes [OpenOperationState.DELIVERED] when
     *   every step is confirmed and [OpenOperationState.RECOVERABLE] otherwise; an empty roll becomes
     *   [OpenOperationState.DELIVERED].
     *
     * A receipt in [OpenOperationState.KEY_CONSUMED] with a cost charged, or in [OpenOperationState.PRIZE_SELECTED]
     * with a currency grant to pay, is left unfinished for the next startup while [economy] gives no economy.
     *
     * A claim that took pending prizes and stopped gives back to the player each one it never started giving, and of
     * each one it started, holds the part it started last as unknown and gives back the rest, as
     * [StorageService.recoverPendingClaims] describes.
     */
    suspend fun recover(before: Instant, server: ServerIdentity): RecoverySummary {
        val receipts = try {
            storage.listOpenOperations(UNFINISHED, before, server.serverId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("recovery", "Could not read the unfinished openings; the next startup recovers them", failure)
            emptyList()
        }
        var refunded = 0
        var kept = 0
        var ended = 0
        var unknown = 0
        for (receipt in receipts) {
            val outcome = recoverOne(receipt)
            if (outcome.refunded) refunded++
            if (outcome.keptPending) kept++
            if (outcome.ended) ended++
            if (outcome.unknown) unknown++
        }
        val claims = try {
            storage.recoverPendingClaims(server.serverId, server.claimPrefix)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("recovery", "Could not end the unfinished claims; the next startup ends them", failure)
            emptyList()
        }
        claims.filter { it.unknown }.forEach { claim ->
            LogUtil.warn(
                "A claim of ${claim.uuid} stopped while giving part of pending prize '${claim.prize.prizeId}' of " +
                    "crate '${claim.prize.crateId}', so whether that part was given is not known; it is not given " +
                    "again, and what the pending prize owes besides it stays pending. /slate audit lists it",
            )
        }
        val summary = RecoverySummary(
            refunded = refunded,
            keptPending = kept,
            unknown = unknown + claims.count { it.unknown },
            claimsReleased = claims.count { !it.unknown },
            ended = ended,
        )
        if (receipts.isNotEmpty() || claims.isNotEmpty()) {
            LogUtil.info(
                "Recovered ${receipts.size} unfinished opening(s) and ${claims.size} pending prize(s) of unfinished " +
                    "claims of this server (${server.serverId}): " +
                    "${summary.refunded} opening(s) refunded, ${summary.keptPending} with parts that never started " +
                    "kept pending for the player to claim, ${summary.ended} ended with nothing left to give, " +
                    "${summary.claimsReleased} pending prize(s) given back to claim, and ${summary.unknown} opening(s) " +
                    "and claim(s) with a part of unknown outcome for staff to check with /slate audit",
            )
        }
        return summary
    }

    private suspend fun recoverOne(receipt: OpenOperation): Outcome {
        val id = receipt.operationId
        if (receipt.selectorVersion == null) {
            return markUnknown(receipt, "holds no selector version, so how far it got is not known")
        }
        return when (receipt.state) {
            OpenOperationState.CREATED -> markUnknown(
                receipt,
                "stopped after the receipt was written before the physical key removal, so whether the key was " +
                    "removed is unconfirmed; the key is not refunded",
            )

            OpenOperationState.KEY_CONSUMED -> {
                val keys = receipt.keysDebited ?: 0
                val charged = receipt.amountCharged ?: BigDecimal.ZERO
                if (charged.signum() > 0 && economy() == null) return waitForEconomy(receipt, "refund its cost")
                val written = refundAsVirtualKeys(
                    storage, dispatcher, economy, id, receipt.uuid, OpenOperationState.KEY_CONSUMED, keys,
                    charged,
                    "$STEP_PREFIX stopped before the prize was selected, refunded",
                    "$STEP_PREFIX key refunded",
                    unchangedFrom = receipt,
                )
                if (written == ReceiptWrite.Written) Outcome.REFUNDED else Outcome.NONE
            }

            OpenOperationState.CHARGING -> {
                val message = "currency withdraw started and is not recorded as done; key refunded, cost not refunded"
                val written = receiptWrite(id, "recover the unfinished withdraw") {
                    storage.advanceOpenOperation(
                        id,
                        setOf(OpenOperationState.CHARGING),
                        OpenTransition(
                            OpenOperationState.UNKNOWN,
                            "$STEP_PREFIX $message",
                            errorMessage = message,
                            creditVirtualKeys = receipt.keysDebited ?: 0,
                            unchangedFrom = receipt,
                        ),
                    )
                }
                if (written == ReceiptWrite.Written) {
                    LogUtil.warn(
                        "The withdraw of the cost of open operation $id of ${receipt.playerName ?: receipt.uuid} " +
                            "started and was not recorded as done; the key was refunded. Check the balance of the player",
                    )
                    Outcome.UNKNOWN
                } else {
                    Outcome.NONE
                }
            }

            OpenOperationState.REFUNDING -> markUnknown(
                receipt,
                "refund of physical keys or money started and is not recorded as done",
            )

            OpenOperationState.PRIZE_SELECTED -> recoverSelected(receipt)

            else -> Outcome.NONE
        }
    }

    private suspend fun recoverSelected(receipt: OpenOperation): Outcome {
        val id = receipt.operationId
        val snapshot = receipt.prizeSnapshot
        if (snapshot == null) {
            if (receipt.deliverySteps.isNotEmpty() || (receipt.prizeId != null && receipt.prizeId != EMPTY_ROLL)) {
                return markUnknown(receipt, "the receipt holds no record of what the prize gives")
            }
            val written = receiptWrite(id, "recover the empty roll") {
                storage.advanceOpenOperation(
                    id,
                    setOf(OpenOperationState.PRIZE_SELECTED),
                    OpenTransition(OpenOperationState.DELIVERED, "$STEP_PREFIX empty roll delivered", unchangedFrom = receipt),
                )
            }
            return if (written == ReceiptWrite.Written) Outcome.ENDED else Outcome.NONE
        }
        val plan = RecoveredPlan.of(receipt.deliverySteps, snapshot)
        val owed = plan.pending
        val pays = plan.grantsToPay.isNotEmpty()
        if (pays && economy() == null) return waitForEconomy(receipt, "pay its currency grants")
        val state = if (plan.steps.all { it.status == DeliveryStepStatus.CONFIRMED }) {
            OpenOperationState.DELIVERED
        } else {
            OpenOperationState.RECOVERABLE
        }
        val attempted = receipt.deliverySteps.count { it.status == DeliveryStepStatus.ATTEMPTED }
        val step = buildList {
            if (!owed.isEmpty()) add("parts that never started kept pending")
            if (plan.grantsToPay.isNotEmpty()) add("planned grants paid")
            if (attempted > 0) add("$attempted started step(s) of unknown outcome not run again")
        }.ifEmpty { listOf("delivery ended") }.joinToString(", ")
        val written = receiptWrite(id, "recover the unfinished delivery") {
            storage.advanceOpenOperation(
                id,
                setOf(OpenOperationState.PRIZE_SELECTED),
                OpenTransition(
                    state,
                    "$STEP_PREFIX $step",
                    errorMessage = if (state == OpenOperationState.DELIVERED) null else "$STEP_PREFIX $step".take(MAX_ERROR_MESSAGE),
                    update = OpenReceiptUpdate(deliverySteps = plan.steps),
                    pending = owed.takeUnless { it.isEmpty() },
                    unchangedFrom = receipt,
                ),
            )
        }
        if (written != ReceiptWrite.Written) return Outcome.NONE
        if (pays) payGrants(receipt, plan)
        return Outcome(keptPending = !owed.isEmpty(), ended = owed.isEmpty() && attempted == 0, unknown = attempted > 0)
    }

    /**
     * Pays the grants [plan] marked started, then records each as confirmed or failed. Only the grant steps are written,
     * over the steps stored then, so a claim that gave the parts kept pending meanwhile keeps what it recorded. A grant
     * whose payment fails is logged for staff to pay by hand.
     */
    private suspend fun payGrants(receipt: OpenOperation, plan: RecoveredPlan) {
        val statuses = mutableMapOf<Int, DeliveryStepStatus>()
        for (position in plan.grantsToPay) {
            val detail = plan.steps[position].detail
            val amount = detail?.toBigDecimalOrNull()
            val notPaid = if (amount == null || amount.signum() <= 0) {
                "the amount $detail cannot be paid"
            } else {
                depositOnEconomyThread(dispatcher, economy(), receipt.uuid, amount)
            }
            statuses[position] = if (notPaid == null) DeliveryStepStatus.CONFIRMED else DeliveryStepStatus.FAILED
            if (notPaid != null) {
                LogUtil.error(
                    "Could not pay the grant $detail of open operation ${receipt.operationId} to " +
                        "${receipt.playerName ?: receipt.uuid}: $notPaid. Pay it by hand",
                )
            }
        }
        receiptWrite(receipt.operationId, "record the grants paid at startup") {
            storage.advanceOpenOperation(
                receipt.operationId,
                setOf(OpenOperationState.RECOVERABLE),
                OpenTransition(OpenOperationState.RECOVERABLE, "$STEP_PREFIX planned grants settled", stepStatuses = statuses),
            )
        }
    }

    /** Leaves [receipt], whose recovery must [what] and finds no economy registered with Vault, for the next startup. */
    private fun waitForEconomy(receipt: OpenOperation, what: String): Outcome {
        LogUtil.warn(
            "Open operation ${receipt.operationId} of ${receipt.playerName ?: receipt.uuid} on crate " +
                "'${receipt.crateId}' is left unfinished for the next startup: its recovery must $what, and no " +
                "economy is registered with Vault",
        )
        return Outcome.NONE
    }

    private suspend fun markUnknown(receipt: OpenOperation, reason: String): Outcome {
        val written = receiptWrite(receipt.operationId, "mark the unfinished opening unknown") {
            storage.advanceOpenOperation(
                receipt.operationId,
                setOf(receipt.state),
                OpenTransition(
                    OpenOperationState.UNKNOWN,
                    "$STEP_PREFIX $reason",
                    errorMessage = "$STEP_PREFIX $reason",
                    unchangedFrom = receipt,
                ),
            )
        }
        if (written != ReceiptWrite.Written) return Outcome.NONE
        LogUtil.warn(
            "Open operation ${receipt.operationId} of ${receipt.playerName ?: receipt.uuid} on crate " +
                "'${receipt.crateId}' stopped with an unknown outcome: $reason. /slate audit lists it",
        )
        return Outcome.UNKNOWN
    }

    /**
     * What the recovery of one receipt did: [refunded] its keys, kept the parts that never started pending when
     * [keptPending], [ended] it with nothing left to give, and left a part of unknown outcome when [unknown].
     */
    private data class Outcome(
        val refunded: Boolean = false,
        val keptPending: Boolean = false,
        val ended: Boolean = false,
        val unknown: Boolean = false,
    ) {
        companion object {
            val NONE = Outcome()
            val REFUNDED = Outcome(refunded = true)
            val ENDED = Outcome(ended = true)
            val UNKNOWN = Outcome(unknown = true)
        }
    }

    companion object {
        /** The start of each receipt step startup recovery writes. */
        const val STEP_PREFIX = RECOVERED_STEP_PREFIX

        /** The states of a receipt an opening left unfinished. */
        val UNFINISHED: Set<OpenOperationState> = OpenOperationState.UNFINISHED

        private const val EMPTY_ROLL = "__empty__"
    }
}

/**
 * What [OpenRecovery.recover] did: [refunded] openings refunded, [keptPending] openings whose parts that never started
 * were kept pending, [ended] openings ended with nothing left to give, [unknown] openings and claims with a part of
 * unknown outcome for staff, and [claimsReleased] pending prizes given back to their player to claim. An opening that
 * kept parts pending and left a part of unknown outcome counts in both [keptPending] and [unknown].
 */
data class RecoverySummary(
    val refunded: Int,
    val keptPending: Int,
    val unknown: Int,
    val claimsReleased: Int,
    val ended: Int = 0,
)

/**
 * The delivery steps of a receipt as startup recovery ends them: [steps] with each planned or pending item, messages,
 * broadcast and command step [DeliveryStepStatus.PENDING] and each planned grant [DeliveryStepStatus.ATTEMPTED],
 * [pending] what those pending steps give, taken from the snapshot of the prize, and [grantsToPay] the positions in
 * [steps] of the grants to pay.
 */
internal data class RecoveredPlan(
    val steps: List<DeliveryStep>,
    val pending: PrizeSnapshot,
    val grantsToPay: List<Int>,
) {
    companion object {
        private val ITEM_NUMBER = Regex("""^item (\d+):""")
        private val ITEM_AMOUNT = Regex(""" x(\d+)$""")

        /**
         * The plan for [steps], the delivery steps of a receipt in [OpenOperationState.PRIZE_SELECTED], from
         * [snapshot], what its prize gave when it was selected. An item step is matched to the item its detail numbers,
         * and owes the amount its detail ends with, or the whole item when it names none; the commands are matched in
         * order. A step that matches no part of [snapshot] stays as it is.
         */
        fun of(steps: List<DeliveryStep>, snapshot: PrizeSnapshot): RecoveredPlan {
            val items = mutableListOf<SnapshotItem>()
            val commands = mutableListOf<String>()
            var messages = false
            var broadcast = false
            val grants = mutableListOf<Int>()
            var commandIndex = 0
            val ended = steps.mapIndexed { position, step ->
                val owed = step.status == DeliveryStepStatus.PLANNED || step.status == DeliveryStepStatus.PENDING
                when (step.type) {
                    DeliveryStep.ITEM -> {
                        val item = ITEM_NUMBER.find(step.detail.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                            ?.let { snapshot.items.getOrNull(it - 1) }
                        if (!owed || item == null) return@mapIndexed step
                        val amount = ITEM_AMOUNT.find(step.detail.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                        items += when (item) {
                            is SnapshotItem.Unbuilt -> item.copy(amount = amount ?: item.amount)
                            is SnapshotItem.Stack -> item.copy(amount = amount ?: item.amount)
                        }
                        step.copy(status = DeliveryStepStatus.PENDING)
                    }

                    DeliveryStep.COMMAND -> {
                        val command = snapshot.commands.getOrNull(commandIndex++)
                        if (!owed || command == null) return@mapIndexed step
                        commands += command
                        step.copy(status = DeliveryStepStatus.PENDING)
                    }

                    DeliveryStep.MESSAGES -> {
                        if (!owed || snapshot.messages.isEmpty()) return@mapIndexed step
                        messages = true
                        step.copy(status = DeliveryStepStatus.PENDING)
                    }

                    DeliveryStep.BROADCAST -> {
                        if (!owed || snapshot.broadcast == null) return@mapIndexed step
                        broadcast = true
                        step.copy(status = DeliveryStepStatus.PENDING)
                    }

                    DeliveryStep.CURRENCY_GRANT -> {
                        if (step.status != DeliveryStepStatus.PLANNED) return@mapIndexed step
                        grants += position
                        step.copy(status = DeliveryStepStatus.ATTEMPTED)
                    }

                    else -> step
                }
            }
            return RecoveredPlan(
                ended,
                PrizeSnapshot(
                    items,
                    commands,
                    if (messages) snapshot.messages else emptyList(),
                    if (broadcast) snapshot.broadcast else null,
                ),
                grants,
            )
        }
    }
}
