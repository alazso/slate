package so.alaz.slate.player

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.Prize
import so.alaz.slate.opening.CommandOutcome
import so.alaz.slate.opening.ItemOutcome
import so.alaz.slate.opening.PrizeDelivery
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.storage.ClosedOperation
import so.alaz.slate.storage.PendingJson
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.PendingPrizeTakenException
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.SnapshotJson
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate

/**
 * Delivers the pending prizes of players. [sendMessage] sends one rendered message template of a prize to a player,
 * and may be called on any thread.
 */
class ClaimService(
    private val storage: StorageService,
    private val crateManager: CrateManager,
    private val dispatcher: Dispatcher,
    private val sendMessage: (Player, String) -> Unit = { player, message ->
        SlateAPI.messages()?.sendTemplate(player, message)
    },
) {
    private val claims = TaskGate()
    private val claiming: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * Delivers what [player]'s pending prizes still owe and keeps the rest pending.
     *
     * One claim runs per player at a time: a claim for a player whose claim is still running returns a summary with
     * [ClaimSummary.inProgress] set and touches nothing. Before it gives anything, the claim removes the rows of the
     * pending prizes it gives through [StorageService.takePendingPrizes], so a claim on another server, or one that
     * read the same rows before them, never gives a row twice: when a row is already gone the claim gives nothing and
     * also returns a summary with [ClaimSummary.inProgress] set. When it ends, it stores again what it kept pending and
     * closes the receipt of each pending prize it gave in full, in one transaction through
     * [StorageService.settleClaim]. A pending prize kept after a part of it was given with an unknown outcome keeps
     * [PendingPrize.outcomeUnknown] set, so the claim that gives the rest closes its receipt with that outcome. A
     * pending prize added while the claim runs is not touched. When taking the rows fails for another reason, the
     * claim gives nothing, logs each row it was taking with what it owes, since the rows may be gone, and returns a
     * summary with [ClaimSummary.failed] set.
     *
     * Each pending prize gives its owed items as far as they fit in the inventory, keeping only the leftover pending,
     * then sends its owed messages, then runs its owed reward commands in order up to the first that does not run,
     * which stays pending with the commands after it. An item whose adding throws, messages whose sending throws, or a
     * command that throws is dropped and never given again, since it may have taken effect. A claim pays no currency
     * grant: an opening pays every grant of its prize, also when the rest of the prize goes pending, so a pending
     * prize owes none. A pending prize that owes nothing is removed. A claim cancelled while it runs gives no further
     * part and still records the parts it gave, so no part is both given and kept pending. Returns an empty summary,
     * and touches nothing, once [close] has begun.
     *
     * A pending prize with a [PendingPrize.snapshot] gives what the snapshot holds, whatever the crate holds now. One
     * without, written before snapshots, gives the owed items and commands of the prize as the crate holds it now and
     * sends no message. When the crate or the prize no longer exists, such a pending prize gives nothing, is logged as
     * a warning and stays pending, so it is given once a prize with the same id is back in a crate with the same id.
     */
    suspend fun claimPending(player: Player): ClaimSummary {
        if (!claims.enter()) {
            return ClaimSummary(total = 0, delivered = 0, remaining = 0)
        }
        try {
            val playerId = player.uniqueId
            if (!claiming.add(playerId)) {
                return IN_PROGRESS
            }
            try {
                return claim(player)
            } finally {
                claiming.remove(playerId)
            }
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

    /** How many pending prizes the player [playerId] has. */
    suspend fun pendingCount(playerId: UUID): Int = storage.getPendingPrizes(playerId).size

    private suspend fun claim(player: Player): ClaimSummary {
        val pending = storage.getPendingPrizes(player.uniqueId)
        if (pending.isEmpty()) {
            return ClaimSummary(total = 0, delivered = 0, remaining = 0)
        }

        val work = mutableListOf<Pair<PendingPrize, Prize?>>()
        var untouched = 0
        for (entry in pending) {
            if (entry.snapshot != null) {
                work += entry to null
                continue
            }
            val prize = crateManager.byId(entry.crateId)?.prizes?.firstOrNull { it.id == entry.prizeId }
            if (prize == null) {
                LogUtil.warn(
                    "Pending prize '${entry.prizeId}' of crate '${entry.crateId}' of ${player.name} was kept before " +
                        "Slate stored what a pending prize gives, and the crate no longer has that prize; it stays " +
                        "pending until a prize with that id is back in the crate",
                )
                untouched++
                continue
            }
            work += entry to prize
        }
        if (work.isEmpty()) {
            return ClaimSummary(total = pending.size, delivered = 0, remaining = untouched)
        }

        try {
            storage.takePendingPrizes(player.uniqueId, work.map { (entry, _) -> entry.id })
        } catch (_: PendingPrizeTakenException) {
            return IN_PROGRESS
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error(
                "claim",
                "Could not take the pending prizes of ${player.name} (${player.uniqueId}) from storage, so whether " +
                    "their rows are still stored is not known; nothing of them was given. If a row is gone, give it " +
                    "by hand: ${work.joinToString("; ") { (entry, _) -> "row ${entry.id}, ${describe(entry)}" }}",
                failure,
            )
            return ClaimSummary(total = pending.size, delivered = 0, remaining = pending.size, failed = true)
        }

        val kept = mutableListOf<PendingPrize>()
        val closed = mutableListOf<ClosedOperation>()
        var delivered = 0
        for ((entry, prize) in work) {
            val outcome = if (prize == null) claimSnapshot(player, entry) else claimParts(player, entry, prize)
            val unknown = entry.outcomeUnknown || outcome.unknown
            if (outcome.left == null) {
                delivered++
                entry.operationId?.let { closed += ClosedOperation(it, unknown) }
            } else {
                kept += outcome.left.copy(outcomeUnknown = unknown)
            }
        }

        // The taken rows are gone from storage, so what was kept is stored again also when the claim was cancelled.
        withContext(NonCancellable) {
            try {
                storage.settleClaim(player.uniqueId, kept, closed)
            } catch (failure: Exception) {
                LogUtil.error(
                    "claim",
                    "Could not store again the pending prizes of ${player.name} (${player.uniqueId}) that the claim " +
                        "kept pending; give them by hand: ${kept.joinToString("; ") { describe(it) }}",
                    failure,
                )
            }
        }
        return ClaimSummary(total = pending.size, delivered = delivered, remaining = kept.size + untouched)
    }

    /** Gives what the snapshot of [entry] holds to [player]. */
    private suspend fun claimSnapshot(player: Player, entry: PendingPrize): Claimed {
        val snapshot = requireNotNull(entry.snapshot)
        if (snapshot.isEmpty()) return Claimed(left = null)
        val (left, unknown) = deliverSnapshot(player, entry, snapshot)
        return Claimed(left = if (left.isEmpty()) null else entry.copy(snapshot = left), unknown = unknown)
    }

    /** Gives what [entry], a pending prize without a snapshot, still owes of [prize] to [player]. */
    private suspend fun claimParts(player: Player, entry: PendingPrize, prize: Prize): Claimed {
        val owed = entry.remaining ?: PendingParts.whole(prize.items.size, prize.commands.size)
        if (owed.isEmpty()) return Claimed(left = null)
        val (left, unknown) = try {
            deliver(player, entry, prize, owed)
        } catch (failure: Exception) {
            if (failure !is EntityUnavailableException && failure !is CancellationException) {
                LogUtil.error(
                    "claim",
                    "Failed to deliver pending prize '${prize.id}' of crate '${entry.crateId}' to ${player.name}; kept pending",
                    failure,
                )
            }
            owed to false
        }
        return when {
            left.isEmpty() -> Claimed(left = null, unknown = unknown)
            left == owed -> Claimed(left = entry, unknown = unknown)
            else -> Claimed(left = entry.copy(remaining = left), unknown = unknown)
        }
    }

    /**
     * Gives [owed] of [prize] to [player] in one task on the player's thread, and returns what is still owed and
     * whether a part was given with an unknown outcome. Throws [EntityUnavailableException] or [CancellationException],
     * having given nothing, when that task does not run.
     */
    private suspend fun deliver(
        player: Player,
        entry: PendingPrize,
        prize: Prize,
        owed: PendingParts,
    ): Pair<PendingParts, Boolean> {
        val where = "pending prize '${prize.id}' of crate '${entry.crateId}' to ${player.name}"
        val (items, commands) = dispatcher.runForPlayer(player) {
            PrizeDelivery.giveItems(player, prize, owed.items) to PrizeDelivery.runCommands(player, prize, owed.commands)
        }
        var unknown = false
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

                is ItemOutcome.Unknown -> {
                    unknown = true
                    LogUtil.error(
                        "claim",
                        "Adding item ${index + 1} of $where to the inventory failed, so how much of it was given is " +
                            "not known; it is no longer pending. Check the inventory of the player",
                        outcome.failure,
                    )
                }
            }
        }
        if (commands.lastOrNull() is CommandOutcome.Unknown) unknown = true
        val commandsLeft = owed.commands.drop(
            commandsDone(commands, where) { position ->
                val index = owed.commands[position]
                "Reward command ${index + 1}" to prize.commands.getOrNull(index)
            },
        )
        return PendingParts(itemsLeft, commandsLeft) to unknown
    }

    /**
     * Gives what [snapshot] of the pending prize [entry] holds to [player] in one task on the player's thread: its
     * items, then its messages, then its commands. Returns what is still owed and whether a part was given with an
     * unknown outcome. Returns [snapshot] unchanged, having given nothing, when that task does not run or fails; only a
     * failure other than [EntityUnavailableException] or [CancellationException] is logged.
     */
    private suspend fun deliverSnapshot(
        player: Player,
        entry: PendingPrize,
        snapshot: PrizeSnapshot,
    ): Pair<PrizeSnapshot, Boolean> {
        val where = "pending prize '${entry.prizeId}' of crate '${entry.crateId}' to ${player.name}"
        val delivered = try {
            dispatcher.runForPlayer(player) {
                val items = PrizeDelivery.giveSnapshotItems(player, entry.prizeId, snapshot)
                val messageFailure = runCatching { snapshot.messages.forEach { sendMessage(player, it) } }.exceptionOrNull()
                Triple(items, messageFailure, PrizeDelivery.runCommands(player, snapshot.commands))
            }
        } catch (failure: Exception) {
            if (failure !is EntityUnavailableException && failure !is CancellationException) {
                LogUtil.error("claim", "Failed to deliver $where; kept pending", failure)
            }
            return snapshot to false
        }
        val (items, messageFailure, commands) = delivered
        var unknown = false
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

                is ItemOutcome.Unknown -> {
                    unknown = true
                    LogUtil.error(
                        "claim",
                        "Adding item ${index + 1} of $where to the inventory failed, so how much of it was given is " +
                            "not known; it is no longer pending. Check the inventory of the player",
                        outcome.failure,
                    )
                }
            }
        }
        if (messageFailure != null) {
            unknown = true
            LogUtil.error(
                "claim",
                "Sending the messages of $where failed, so which of them were sent is not known; they are not sent again",
                messageFailure,
            )
        }
        if (commands.lastOrNull() is CommandOutcome.Unknown) unknown = true
        val commandsLeft = snapshot.commands.drop(
            commandsDone(commands, where) { position -> "Reward command ${position + 1}" to snapshot.commands[position] },
        )
        return PrizeSnapshot(itemsLeft, commandsLeft) to unknown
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

    /** [entry] for a log line that staff can give it from. */
    private fun describe(entry: PendingPrize): String =
        "prize '${entry.prizeId}' of crate '${entry.crateId}'" +
            (entry.snapshot?.let { " giving ${SnapshotJson.write(it)}" } ?: "") +
            (entry.remaining?.let { " owing ${PendingJson.write(it)}" } ?: "")

    /**
     * What a claim did with one pending prize: [left] is the pending prize still owed, or null when it was given in
     * full, and [unknown] is true when a part of it was given with an unknown outcome.
     */
    private data class Claimed(val left: PendingPrize?, val unknown: Boolean = false)

    private companion object {
        val IN_PROGRESS = ClaimSummary(total = 0, delivered = 0, remaining = 0, inProgress = true)
    }
}

/**
 * What a claim did: of the [total] pending prizes it found, it gave [delivered] in full and [remaining] are still
 * pending. [inProgress] is true when the claim did nothing because another claim of the same player was running or
 * had already taken those pending prizes. [failed] is true when the claim gave nothing because taking the pending
 * prizes from storage failed; [remaining] then counts every pending prize found, whether or not its row is still
 * stored.
 */
data class ClaimSummary(
    val total: Int,
    val delivered: Int,
    val remaining: Int,
    val inProgress: Boolean = false,
    val failed: Boolean = false,
)
