package so.alaz.slate.opening

import io.mockk.coEvery
import java.math.BigDecimal
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import so.alaz.slate.crate.Prize
import so.alaz.slate.prize.PrizeSelection
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.StorageService

/** A selection of [prize] with the seed 42, the first draw 0.5 and the chance 1. */
fun selection(prize: Prize?): PrizeSelection = PrizeSelection(prize, seed = 42L, rollValue = 0.5, effectiveChance = 1.0)

/**
 * Stubs the receipt calls of the mock [storage]: no request id has a receipt, each receipt is written as given and
 * runs [onDebit] when it debits virtual keys, and each update changes the receipt written. Returns the receipts by
 * operation id.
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
