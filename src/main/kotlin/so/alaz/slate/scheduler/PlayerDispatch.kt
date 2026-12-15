package so.alaz.slate.scheduler

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * Runs [task] on the region thread owning [player], suspends until it has run, and returns what it returns or
 * throws what it throws.
 *
 * The task is dispatched with [ThreadTag.entity] and the player's id. A [Scheduler] looks the player up by that id
 * when the dispatch is made, so after a quit and a rejoin it finds the new [Player] object. When the task comes to
 * run, [onlinePlayer] looks the id up again, and when the player online under it is not [player] the task does not
 * run and [EntityUnavailableException] is thrown.
 *
 * Throws [EntityUnavailableException], and [task] never runs, when the player is offline, retires before the task
 * runs, or the dispatcher refuses the task because Slate is disabling. A [Scheduler] refuses every task that has not
 * started when [Scheduler.close] runs, so a coroutine waiting here then resumes with that exception.
 *
 * Running [task] and cancelling the calling coroutine exclude each other, and the first to happen wins. A coroutine
 * cancelled before [task] starts, or before this is called, throws its [CancellationException], and [task] never
 * runs. Once [task] has started, the coroutine waits for it without being cancellable and returns what it returns or
 * throws what it throws, also when it was cancelled meanwhile.
 */
suspend fun <T> Dispatcher.runForPlayer(
    player: Player,
    onlinePlayer: (UUID) -> Player? = Bukkit::getPlayer,
    task: () -> T,
): T {
    currentCoroutineContext().ensureActive()
    val id = player.uniqueId
    val claimed = AtomicBoolean()
    val outcome = CompletableFuture<T>()
    dispatch(
        ThreadTag.entity(id),
        Supplier<Unit> {
            if (claimed.compareAndSet(false, true)) {
                try {
                    if (onlinePlayer(id) !== player) {
                        throw EntityUnavailableException(id)
                    }
                    outcome.complete(task())
                } catch (failure: Throwable) {
                    outcome.completeExceptionally(failure)
                }
            }
        },
    ).whenComplete { _, refusal ->
        if (refusal != null) {
            outcome.completeExceptionally((refusal as? CompletionException)?.cause ?: refusal)
        }
    }
    try {
        // The copy is what a cancelled await cancels, so the outcome stays open for the task.
        return outcome.copy().await()
    } catch (cancelled: CancellationException) {
        if (claimed.compareAndSet(false, true)) {
            throw cancelled
        }
        return withContext(NonCancellable) { outcome.await() }
    }
}

/**
 * Runs [task] at once when the calling thread owns [player], and otherwise on the region thread owning [player]
 * through [Scheduler.entity], which drops it when the player is gone or Slate is not enabled.
 */
fun Scheduler.runOnPlayerThread(player: Player, task: () -> Unit) {
    if (Bukkit.isOwnedByCurrentRegion(player)) {
        task()
    } else {
        entity(player, task)
    }
}
