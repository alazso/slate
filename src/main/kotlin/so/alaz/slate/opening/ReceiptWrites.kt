package so.alaz.slate.opening

import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.function.Supplier
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.future.await
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationMovedException
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenOperationUnknownException
import so.alaz.slate.storage.OpenTransition
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException

/** What a conditional write of a receipt did. */
internal sealed interface ReceiptWrite {
    /** The write was stored. */
    data object Written : ReceiptWrite

    /** The write failed with [failure] and was not stored. */
    data class NotWritten(val failure: Exception) : ReceiptWrite

    /** The receipt was in another state, so nothing was written: startup recovery or another server ended it. */
    data class Moved(val failure: OpenOperationMovedException) : ReceiptWrite

    /** Whether the write was stored is not known. Startup recovery ends the receipt from what is stored. */
    data class Unknown(val failure: OpenOperationUnknownException) : ReceiptWrite

    /** Whether the operation stops here, leaving the receipt to startup recovery or to whoever moved it. */
    val stops: Boolean
        get() = this is Moved || this is Unknown
}

/**
 * Runs [write], a conditional write of the receipt [operationId], and gives what it did. A failure is logged with
 * [what]. Call without being cancellable.
 */
internal suspend fun receiptWrite(operationId: String, what: String, write: suspend () -> Unit): ReceiptWrite = try {
    write()
    ReceiptWrite.Written
} catch (moved: OpenOperationMovedException) {
    val found = if (moved.changed) "it changed since it was read" else "it is ${moved.actual ?: "not stored"}"
    LogUtil.warn("Could not $what for open operation $operationId: $found; the opening stops there")
    ReceiptWrite.Moved(moved)
} catch (unknown: OpenOperationUnknownException) {
    LogUtil.error(
        "opening",
        "Could not $what for open operation $operationId: whether it was stored is not known, so the opening stops " +
            "there and the next startup ends it from what is stored",
        unknown,
    )
    ReceiptWrite.Unknown(unknown)
} catch (failure: Exception) {
    if (failure is CancellationException) throw failure
    LogUtil.error("opening", "Could not $what for open operation $operationId", failure)
    ReceiptWrite.NotWritten(failure)
}

/**
 * Deposits [amount] to [playerId] through [economy] on the thread it names for the player. Returns null once the money
 * moved, or why it did not: no economy is registered with Vault, the economy's thread took no task, or the deposit
 * was refused or threw.
 */
internal suspend fun depositOnEconomyThread(
    dispatcher: Dispatcher,
    economy: EconomyProvider?,
    playerId: UUID,
    amount: BigDecimal,
): String? {
    if (economy == null) return "no economy is registered with Vault"
    return try {
        dispatcher.dispatch(
            economy.thread(playerId),
            Supplier {
                try {
                    val result = economy.deposit(playerId, amount)
                    if (result.moved()) null else "${result.status()} ${result.message().orEmpty()}".trim()
                } catch (failure: Exception) {
                    "${failure.javaClass.simpleName}: ${failure.message}"
                } catch (failure: LinkageError) {
                    "${failure.javaClass.simpleName}: ${failure.message}"
                }
            },
        ).await()
    } catch (_: RejectedExecutionException) {
        "the economy's thread took no task"
    } catch (_: EntityUnavailableException) {
        "the economy's thread took no task"
    }
}

/**
 * Refunds the receipt [operationId] of [playerId] from the state [from] as virtual keys, once: [keys] virtual keys of
 * its crate are credited in the transaction that moves the receipt on, and [cost], when above 0, is deposited back.
 * Without a cost the receipt moves to [OpenOperationState.FAILED] with [reason]. With one it moves to
 * [OpenOperationState.REFUNDING] with the keys credited, the cost is deposited, and it then moves to
 * [OpenOperationState.FAILED]; a deposit that does not move the money is logged as an error for staff to pay by hand
 * and recorded on the receipt. [step] is the receipt step of the refund. When [unchangedFrom] is set, the first write
 * is made only when the receipt still holds its delivery steps and amount charged, as [OpenTransition.unchangedFrom]
 * describes. Returns what the first write did. Call without being cancellable.
 */
internal suspend fun refundAsVirtualKeys(
    storage: StorageService,
    dispatcher: Dispatcher,
    economy: () -> EconomyProvider?,
    operationId: String,
    playerId: UUID,
    from: OpenOperationState,
    keys: Int,
    cost: BigDecimal,
    reason: String,
    step: String,
    unchangedFrom: OpenOperation? = null,
): ReceiptWrite {
    if (cost.signum() <= 0) {
        return receiptWrite(operationId, "refund the key") {
            storage.advanceOpenOperation(
                operationId,
                setOf(from),
                OpenTransition(
                    OpenOperationState.FAILED,
                    step,
                    errorMessage = reason,
                    creditVirtualKeys = keys,
                    unchangedFrom = unchangedFrom,
                ),
            )
        }
    }
    val started = receiptWrite(operationId, "refund the key and start the refund of the cost") {
        storage.advanceOpenOperation(
            operationId,
            setOf(from),
            OpenTransition(
                OpenOperationState.REFUNDING,
                "$step, cost refund started",
                creditVirtualKeys = keys,
                unchangedFrom = unchangedFrom,
            ),
        )
    }
    if (started != ReceiptWrite.Written) return started
    val notMoved = depositOnEconomyThread(dispatcher, economy(), playerId, cost)
    if (notMoved != null) {
        LogUtil.error(
            "Could not refund the cost ${cost.toPlainString()} of open operation $operationId to $playerId: $notMoved. " +
                "Pay it back by hand",
        )
    }
    receiptWrite(operationId, "record the refund of the cost") {
        storage.advanceOpenOperation(
            operationId,
            setOf(OpenOperationState.REFUNDING),
            OpenTransition(
                OpenOperationState.FAILED,
                if (notMoved == null) "cost refunded" else "cost not refunded: $notMoved",
                errorMessage = if (notMoved == null) reason else "$reason; cost not refunded".take(MAX_ERROR_MESSAGE),
            ),
        )
    }
    return started
}

/** The longest error message a receipt holds. */
internal const val MAX_ERROR_MESSAGE = 512
