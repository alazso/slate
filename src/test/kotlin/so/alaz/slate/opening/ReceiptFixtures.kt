package so.alaz.slate.opening

import io.mockk.coEvery
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import so.alaz.slate.crate.Prize
import so.alaz.slate.prize.PrizeSelection
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationMovedException
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.OpenTransition
import so.alaz.slate.storage.StorageService

/** A selection of [prize] with the seed 42, the first draw 0.5 and the chance 1. */
fun selection(prize: Prize?): PrizeSelection = PrizeSelection(prize, seed = 42L, rollValue = 0.5, effectiveChance = 1.0)

/**
 * Stubs the receipt calls of the mock [storage]: no request id has a receipt, each receipt is written as given and
 * runs [onDebit] when it debits virtual keys, and each update changes the receipt written. A move of a receipt applies
 * its transition when the receipt is in one of the states it expects and still holds the delivery steps and amount
 * charged of [OpenTransition.unchangedFrom], and throws [OpenOperationMovedException] otherwise; each part of the transaction is also passed to the call of [storage] that writes it alone, so a test
 * asserts on [StorageService.logOpen], [StorageService.addPendingSnapshot] and [StorageService.addVirtualKeys]. Returns
 * the receipts by operation id.
 */
fun stubReceipts(storage: StorageService, onDebit: () -> Unit = {}): Map<String, OpenOperation> {
    val receipts = ConcurrentHashMap<String, OpenOperation>()
    coEvery { storage.findOpenOperationByRequest(any(), any(), any()) } returns null
    coEvery { storage.recordOpenOperation(any(), any()) } answers {
        val create = firstArg<OpenOperationCreate>()
        if (secondArg<Boolean>()) onDebit()
        create.written().also { receipts[it.operationId] = it }
    }
    coEvery { storage.updateOpenOperation(any(), any(), any(), any()) } answers {
        val operationId = firstArg<String>()
        receipts.computeIfPresent(operationId) { _, receipt ->
            receipt.copy(state = secondArg(), prizeId = thirdArg(), errorMessage = arg(3))
        } ?: placeholder(operationId, secondArg())
    }
    coEvery { storage.updateOpenReceipt(any(), any()) } answers {
        val operationId = firstArg<String>()
        val update = secondArg<OpenReceiptUpdate>()
        receipts.computeIfPresent(operationId) { _, receipt -> receipt.with(update) }
            ?: placeholder(operationId, OpenOperationState.KEY_CONSUMED)
    }
    coEvery { storage.appendOpenOperationStep(any(), any(), any()) } returns Unit
    coEvery { storage.advanceOpenOperation(any(), any(), any()) } coAnswers {
        val operationId = firstArg<String>()
        val from = secondArg<Set<OpenOperationState>>()
        val transition = thirdArg<OpenTransition>()
        val current = receipts[operationId] ?: placeholder(operationId, from.first())
        if (current.state !in from) throw OpenOperationMovedException(operationId, from, current.state)
        transition.unchangedFrom?.let { read ->
            val charged = (read.amountCharged ?: BigDecimal.ZERO).compareTo(current.amountCharged ?: BigDecimal.ZERO)
            if (read.deliverySteps != current.deliverySteps || charged != 0) {
                throw OpenOperationMovedException(operationId, from, current.state, changed = true)
            }
        }
        val moved = current.with(transition.update).copy(
            state = transition.to,
            prizeId = transition.prizeId ?: current.prizeId,
            errorMessage = transition.errorMessage ?: current.errorMessage,
        )
        receipts[operationId] = moved
        transition.openLog?.let { storage.logOpen(moved.uuid, moved.crateId, it.prizeId, it.prizeName, it.keyType) }
        transition.pending?.let { storage.addPendingSnapshot(moved.uuid, moved.crateId, moved.prizeId.orEmpty(), it, operationId) }
        if (transition.creditVirtualKeys > 0) storage.addVirtualKeys(moved.uuid, moved.crateId, transition.creditVirtualKeys)
        moved
    }
    return receipts
}

private fun OpenOperationCreate.written(): OpenOperation {
    val now = Instant.now()
    return OpenOperation(
        operationId = operationId,
        requestId = requestId,
        uuid = uuid,
        crateId = crateId,
        keyType = keyType,
        state = state,
        prizeId = null,
        errorMessage = errorMessage,
        createdAt = now,
        updatedAt = now,
        playerName = playerName,
        contentHash = contentHash,
        selectorVersion = selectorVersion,
        keysDebited = keysDebited,
        amountCharged = BigDecimal.ZERO,
        limitReservations = limitReservations,
        serverId = serverId,
    )
}

private fun OpenOperation.with(update: OpenReceiptUpdate) = copy(
    amountCharged = update.amountCharged ?: amountCharged,
    pityBefore = update.pityBefore ?: pityBefore,
    pityAfter = update.pityAfter ?: pityAfter,
    rollValue = update.rollValue ?: rollValue,
    rollSeed = update.rollSeed ?: rollSeed,
    effectiveChance = update.effectiveChance ?: effectiveChance,
    deliverySteps = update.deliverySteps ?: deliverySteps,
    prizeSnapshot = update.prizeSnapshot ?: prizeSnapshot,
)

private fun placeholder(operationId: String, state: OpenOperationState) = OpenOperation(
    operationId = operationId,
    requestId = null,
    uuid = java.util.UUID(0, 0),
    crateId = "",
    keyType = so.alaz.slate.key.KeyType.Virtual,
    state = state,
    prizeId = null,
    errorMessage = null,
    createdAt = Instant.EPOCH,
    updatedAt = Instant.EPOCH,
)
