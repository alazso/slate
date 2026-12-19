package so.alaz.slate.player

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.Prize
import so.alaz.slate.opening.CommandOutcome
import so.alaz.slate.opening.ItemOutcome
import so.alaz.slate.opening.PrizeDelivery
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate

class ClaimService(
    private val storage: StorageService,
    private val crateManager: CrateManager,
    private val dispatcher: Dispatcher,
) {
    private val claims = TaskGate()

    /**
     * Delivers what [player]'s pending prizes still owe and keeps the rest pending. Each pending prize gives its owed
     * items as far as they fit in the inventory, keeping only the leftover pending, then runs its owed reward commands
     * in order up to the first that does not run, which stays pending with the commands after it. An item whose adding
     * throws, or a command that throws, is dropped and never given again, since it may have taken effect. A claim pays no
     * currency grant and sends no message, so a pending prize that owes no item and no command is removed. Storage is
     * rewritten only when a pending prize changed. A claim cancelled while it runs gives no further part and still
     * records the parts it gave, so no part is both given and kept pending. Returns an empty summary, and touches
     * nothing, once [close] has begun.
     */
    suspend fun claimPending(player: Player): ClaimSummary {
        if (!claims.enter()) {
            return ClaimSummary(total = 0, delivered = 0, remaining = 0)
        }
        try {
            return claim(player)
        } finally {
            claims.exit()
        }
    }

    /**
     * Refuses every later claim, then waits up to [wait] for the running ones to end. Returns how many are still
     * running: 0 once all have ended. Slate calls this while it disables, after the scheduler has closed and before
     * storage closes, so a running claim writes back the prizes it kept pending.
     */
    fun close(wait: java.time.Duration): Int = claims.close(wait)

    suspend fun pendingCount(player: Player): Int = storage.getPendingPrizes(player.uniqueId).size

    private suspend fun claim(player: Player): ClaimSummary {
        val pending = storage.getPendingPrizes(player.uniqueId)
        if (pending.isEmpty()) {
            return ClaimSummary(total = 0, delivered = 0, remaining = 0)
        }

        val remaining = mutableListOf<PendingPrize>()
        var delivered = 0
        var changed = false
        for (entry in pending) {
            val crate = crateManager.byId(entry.crateId)
            val prize = crate?.prizes?.firstOrNull { it.id == entry.prizeId }
            if (prize == null) {
                remaining += entry
                continue
            }
            val owed = entry.remaining ?: PendingParts.whole(prize.items.size, prize.commands.size)
            if (owed.isEmpty()) {
                changed = true
                delivered++
                continue
            }
            val left = try {
                deliver(player, entry, prize, owed)
            } catch (failure: Exception) {
                if (failure !is EntityUnavailableException && failure !is CancellationException) {
                    LogUtil.error(
                        "claim",
                        "Failed to deliver pending prize '${prize.id}' of crate '${entry.crateId}' to ${player.name}; kept pending",
                        failure,
                    )
                }
                owed
            }
            if (left.isEmpty()) {
                changed = true
                delivered++
                continue
            }
            if (left == owed) {
                remaining += entry
                continue
            }
            changed = true
            remaining += entry.copy(remaining = left)
        }

        // The parts given before the claim was cancelled are still removed from the pending prizes.
        withContext(NonCancellable) {
            if (changed) {
                storage.clearPendingPrizes(player.uniqueId)
                for (entry in remaining) {
                    storage.addPendingPrize(player.uniqueId, entry.crateId, entry.prizeId, entry.remaining)
                }
            }
        }
        return ClaimSummary(total = pending.size, delivered = delivered, remaining = remaining.size)
    }

    /**
     * Gives [owed] of [prize] to [player] in one task on the player's thread, and returns what is still owed. Throws
     * [EntityUnavailableException] or [CancellationException], having given nothing, when that task does not run.
     */
    private suspend fun deliver(player: Player, entry: PendingPrize, prize: Prize, owed: PendingParts): PendingParts {
        val where = "pending prize '${prize.id}' of crate '${entry.crateId}' to ${player.name}"
        val (items, commands) = dispatcher.runForPlayer(player) {
            PrizeDelivery.giveItems(player, prize, owed.items) to PrizeDelivery.runCommands(player, prize, owed.commands)
        }
        val itemsLeft = mutableMapOf<Int, Int?>()
        for ((index, outcome) in items) {
            when (outcome) {
                is ItemOutcome.Placed -> when {
                    outcome.left == 0 -> Unit
                    outcome.given == 0 -> itemsLeft[index] = owed.items[index]
                    else -> itemsLeft[index] = outcome.left
                }

                is ItemOutcome.Invalid -> {
                    itemsLeft[index] = owed.items[index]
                    LogUtil.error("claim", "Could not build item ${index + 1} of $where; kept pending", outcome.failure)
                }

                is ItemOutcome.Unknown -> LogUtil.error(
                    "claim",
                    "Adding item ${index + 1} of $where to the inventory failed, so how much of it was given is not " +
                        "known; it is no longer pending. Check the inventory of the player",
                    outcome.failure,
                )
            }
        }
        val commandsLeft = when (val stopped = commands.lastOrNull()) {
            CommandOutcome.NotRun -> {
                val index = owed.commands[commands.lastIndex]
                LogUtil.error(
                    "claim",
                    "Reward command ${index + 1} of $where did not run; it and the commands after it are kept pending",
                    IllegalStateException("Command delivery failed for '${prize.commands.getOrNull(index)}'"),
                )
                owed.commands.drop(commands.lastIndex)
            }

            is CommandOutcome.Unknown -> {
                val index = owed.commands[commands.lastIndex]
                LogUtil.error(
                    "claim",
                    "Reward command ${index + 1} of $where threw, so whether it took effect is not known; it is not run again",
                    stopped.failure,
                )
                owed.commands.drop(commands.size)
            }

            CommandOutcome.Ran, null -> owed.commands.drop(commands.size)
        }
        return PendingParts(itemsLeft, commandsLeft)
    }
}

data class ClaimSummary(
    val total: Int,
    val delivered: Int,
    val remaining: Int,
)
