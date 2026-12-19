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
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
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
     *
     * A pending prize with a [PendingPrize.snapshot] gives what the snapshot holds, whatever the crate holds now. One
     * without, written before snapshots, gives the owed parts of the prize as the crate holds it now. When the crate
     * or the prize no longer exists, such a pending prize gives nothing, is logged as a warning and stays pending, so
     * it is given once a prize with the same id is back in a crate with the same id.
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
            val snapshot = entry.snapshot
            if (snapshot != null) {
                val left = if (snapshot.isEmpty()) snapshot else deliverSnapshot(player, entry, snapshot)
                when {
                    left.isEmpty() -> {
                        changed = true
                        delivered++
                    }

                    left == snapshot -> remaining += entry
                    else -> {
                        changed = true
                        remaining += entry.copy(snapshot = left)
                    }
                }
                continue
            }
            val crate = crateManager.byId(entry.crateId)
            val prize = crate?.prizes?.firstOrNull { it.id == entry.prizeId }
            if (prize == null) {
                LogUtil.warn(
                    "Pending prize '${entry.prizeId}' of crate '${entry.crateId}' of ${player.name} was kept before " +
                        "Slate stored what a pending prize gives, and the crate no longer has that prize; it stays " +
                        "pending until a prize with that id is back in the crate",
                )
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
                    val snapshot = entry.snapshot
                    if (snapshot != null) {
                        storage.addPendingSnapshot(player.uniqueId, entry.crateId, entry.prizeId, snapshot)
                    } else {
                        storage.addPendingPrize(player.uniqueId, entry.crateId, entry.prizeId, entry.remaining)
                    }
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
        val commandsLeft = owed.commands.drop(
            commandsDone(commands, where) { position ->
                val index = owed.commands[position]
                "Reward command ${index + 1}" to prize.commands.getOrNull(index)
            },
        )
        return PendingParts(itemsLeft, commandsLeft)
    }

    /**
     * Gives what [snapshot] of the pending prize [entry] holds to [player] in one task on the player's thread, and
     * returns what is still owed. Returns [snapshot] unchanged, having given nothing, when that task does not run or
     * fails; only a failure other than [EntityUnavailableException] or [CancellationException] is logged.
     */
    private suspend fun deliverSnapshot(player: Player, entry: PendingPrize, snapshot: PrizeSnapshot): PrizeSnapshot {
        val where = "pending prize '${entry.prizeId}' of crate '${entry.crateId}' to ${player.name}"
        val (items, commands) = try {
            dispatcher.runForPlayer(player) {
                PrizeDelivery.giveSnapshotItems(player, entry.prizeId, snapshot) to
                    PrizeDelivery.runCommands(player, snapshot.commands)
            }
        } catch (failure: Exception) {
            if (failure !is EntityUnavailableException && failure !is CancellationException) {
                LogUtil.error("claim", "Failed to deliver $where; kept pending", failure)
            }
            return snapshot
        }
        val itemsLeft = mutableListOf<SnapshotItem>()
        for ((index, outcome) in items) {
            val owed = snapshot.items[index]
            when (outcome) {
                is ItemOutcome.Placed -> when {
                    outcome.left == 0 -> Unit
                    outcome.given == 0 -> itemsLeft += owed
                    else -> itemsLeft += leftOf(owed, outcome)
                }

                is ItemOutcome.Invalid -> {
                    itemsLeft += owed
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
        val commandsLeft = snapshot.commands.drop(
            commandsDone(commands, where) { position -> "Reward command ${position + 1}" to snapshot.commands[position] },
        )
        return PrizeSnapshot(itemsLeft, commandsLeft)
    }

    /**
     * What is still owed of [owed] after [outcome] gave part of it: the same item for the number left. An item that
     * was built at the claim keeps the encoded unit of what did not fit, when there is one.
     */
    private fun leftOf(owed: SnapshotItem, outcome: ItemOutcome.Placed): SnapshotItem = when (owed) {
        is SnapshotItem.Stack -> owed.copy(amount = outcome.left)
        is SnapshotItem.Unbuilt -> outcome.leftover?.let { SnapshotItem.Stack(it, outcome.left) } ?: owed.copy(amount = outcome.left)
    }

    /**
     * How many of the owed commands, in order, are done after [outcomes], the outcomes of those that started: each
     * that ran, and one that threw, which is logged and never run again since it may have taken effect. One that did
     * not run is logged and stays owed with the commands after it. [describe] gives the label and the text of the
     * owed command at a position, for the log.
     */
    private fun commandsDone(
        outcomes: List<CommandOutcome>,
        where: String,
        describe: (Int) -> Pair<String, String?>,
    ): Int = when (val stopped = outcomes.lastOrNull()) {
        CommandOutcome.NotRun -> {
            val (label, command) = describe(outcomes.lastIndex)
            LogUtil.error(
                "claim",
                "$label of $where did not run; it and the commands after it are kept pending",
                IllegalStateException("Command delivery failed for '$command'"),
            )
            outcomes.lastIndex
        }

        is CommandOutcome.Unknown -> {
            val (label, _) = describe(outcomes.lastIndex)
            LogUtil.error(
                "claim",
                "$label of $where threw, so whether it took effect is not known; it is not run again",
                stopped.failure,
            )
            outcomes.size
        }

        CommandOutcome.Ran, null -> outcomes.size
    }
}

data class ClaimSummary(
    val total: Int,
    val delivered: Int,
    val remaining: Int,
)
