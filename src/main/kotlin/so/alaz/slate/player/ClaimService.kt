package so.alaz.slate.player

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.Prize
import so.alaz.slate.opening.CommandOutcome
import so.alaz.slate.opening.ItemOutcome
import so.alaz.slate.opening.PrizeDelivery
import so.alaz.slate.opening.RewardPlaceholders
import so.alaz.slate.opening.RewardWinner
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.storage.ClaimPart
import so.alaz.slate.storage.ClosedOperation
import so.alaz.slate.storage.PendingJson
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.PendingPrizeTakenException
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.SnapshotJson
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate

/**
 * Delivers the pending prizes of players. Each claim takes its rows for [server], under an id that starts with
 * [ServerIdentity.claimPrefix], so startup recovery of the same server ends the claims an earlier run left and no other
 * server ends them. [sendMessage] sends one rendered message template of a prize to a player, and [sendBroadcast]
 * sends the rendered broadcast of a prize to every player online, each with the built-in placeholders of the winner as
 * [RewardPlaceholders] fills them; both are called on the thread that owns the player.
 */
class ClaimService(
    private val storage: StorageService,
    private val crateManager: CrateManager,
    private val dispatcher: Dispatcher,
    private val server: ServerIdentity = ServerIdentity(UUID.randomUUID().toString()),
    private val sendBroadcast: (Player, String, RewardWinner) -> Unit = RewardPlaceholders::broadcast,
    private val sendMessage: (Player, String, RewardWinner) -> Unit = RewardPlaceholders::sendMessage,
) {
    private val claims = TaskGate()
    private val claiming: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /**
     * Delivers what [player]'s pending prizes still owe and keeps the rest pending.
     *
     * One claim runs per player at a time: a claim for a player whose claim is still running returns a summary with
     * [ClaimSummary.inProgress] set and touches nothing. Before it gives anything, the claim takes the rows of the
     * pending prizes it gives through [StorageService.takePendingPrizes], so a claim on another server, or one that
     * read the same rows before them, never gives a row twice: when a row is already taken the claim gives nothing and
     * also returns a summary with [ClaimSummary.inProgress] set. It gives each pending prize part by part, in the
     * order of [ClaimPart], and before each part records through [StorageService.startPendingClaim] that the part
     * starts and what the row still owes; it gives no further part of a row once a start is not stored. Startup
     * recovery after a crash therefore never gives a started part again and gives back the rest of the row. Once it
     * has given a pending prize, and before it starts the next, it removes the row, stores again what it kept pending
     * and closes the receipt when the pending prize was given in full, in one transaction through
     * [StorageService.settleClaim], so a crash leaves to staff only the part whose delivery was running. When it ends,
     * it stores again the rows it took and never started, in one more such transaction. A pending prize kept after a
     * part of it was given with an unknown outcome keeps [PendingPrize.outcomeUnknown] set, so the claim that gives the
     * rest closes its receipt with that outcome. A pending prize added while the claim runs is not touched. When
     * taking the rows fails for another reason, the claim gives nothing, logs each row it was taking with what it
     * owes, since the rows may be gone, and returns a summary with [ClaimSummary.failed] set.
     *
     * Each pending prize gives its owed items in one task on the player's thread as far as they fit in the inventory,
     * keeping only the leftover pending, and saves the player's data with `Player#saveData` once they are added, then
     * sends its owed messages in one more task, then its owed broadcast in one more, then runs its owed reward commands
     * in order, one per task, up to the first that does not run, which stays pending with the commands after it, or
     * that throws, after which the commands after it stay pending. An item whose adding throws, messages or a broadcast
     * whose sending throws, or a command that throws is dropped and never given again, since it may have taken effect.
     * The placeholders of the items, messages, broadcast and commands are filled in for the player who claims, whose
     * UUID is the one the pending prize is stored under, and for the crate of the pending prize.
     * A claim pays no currency grant: an opening pays every grant of its prize, also when the rest of the prize goes
     * pending, so a pending prize owes none. A pending prize that owes nothing is removed. A claim cancelled while it
     * runs gives no further part and still records the parts it gave, so no part is both given and kept pending.
     * Returns an empty summary, and touches nothing, once [close] has begun.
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

        val claimId = server.newClaimId()
        try {
            storage.takePendingPrizes(player.uniqueId, work.map { (entry, _) -> entry.id }, claimId, server.serverId)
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

        val unstarted = mutableListOf<PendingPrize>()
        var kept = 0
        var delivered = 0
        for ((entry, prize) in work) {
            val row = RowClaim(player, claimId, entry)
            when (val end = if (prize == null) claimSnapshot(row) else claimParts(row, prize)) {
                RowEnd.Released -> Unit
                RowEnd.Unstarted -> unstarted += entry
                is RowEnd.Given -> {
                    val unknown = entry.outcomeUnknown || end.unknown
                    val left = end.left?.copy(outcomeUnknown = unknown)
                    if (left == null) delivered++ else kept++
                    val closed = if (left == null) entry.operationId?.let { ClosedOperation(it, unknown) } else null
                    // The outcome of a started row is stored before the next row starts, so startup recovery after a
                    // crash leaves to staff only the part whose delivery was running.
                    withContext(NonCancellable) { settle(player, claimId, entry, left, closed) }
                }
            }
        }

        if (unstarted.isNotEmpty()) {
            // The taken rows are held by this claim, so they are given back also when it was cancelled.
            withContext(NonCancellable) {
                try {
                    storage.settleClaim(player.uniqueId, claimId, unstarted.map { it.id }, unstarted, emptyList())
                } catch (failure: Exception) {
                    LogUtil.error(
                        "claim",
                        "Could not give back the pending prizes of ${player.name} (${player.uniqueId}) that the claim " +
                            "never started giving; the next startup gives them back: " +
                            unstarted.joinToString("; ") { describe(it) },
                        failure,
                    )
                }
            }
        }
        return ClaimSummary(total = pending.size, delivered = delivered, remaining = kept + unstarted.size + untouched)
    }

    /**
     * Stores what the claim [claimId] did with the started row of [entry]: removes the row, stores [left] again as a
     * new row when part of it is still owed, and closes [closed], in one transaction. A failure is logged with what
     * was given and what is still owed; the row then stays held with the part the claim started last, so the next
     * startup lists that part for staff and gives back the rest.
     */
    private suspend fun settle(player: Player, claimId: String, entry: PendingPrize, left: PendingPrize?, closed: ClosedOperation?) {
        try {
            storage.settleClaim(player.uniqueId, claimId, listOf(entry.id), listOfNotNull(left), listOfNotNull(closed))
        } catch (failure: Exception) {
            LogUtil.error(
                "claim",
                "Could not store what the claim of ${player.name} (${player.uniqueId}) gave of ${describe(entry)}; " +
                    "/slate audit lists it after the next startup. " +
                    (left?.let { "Still owed: ${describe(it)}" } ?: "It was given in full"),
                failure,
            )
        }
    }

    /** Saves the data of [player], to whom the items of [where] were just given. Call on the player's thread. */
    private fun saveData(player: Player, where: String) {
        try {
            player.saveData()
        } catch (failure: Exception) {
            LogUtil.error("claim", "Could not save the data of ${player.name} after giving the items of $where", failure)
        }
    }

    /** What recording the start of a part did. [NOT_STORED] is also given for a claim cancelled before the start. */
    private enum class Start { STARTED, RELEASED, NOT_STORED }

    /** How the claim of one pending prize row ended. */
    private sealed interface RowEnd {
        /** The claim no longer held the row when it recorded the start of a part, as when startup recovery released it. */
        data object Released : RowEnd

        /** No part started, so nothing of the row was given. */
        data object Unstarted : RowEnd

        /**
         * At least one part started, or the row owed nothing. [left] is the pending prize still owed, or null when it
         * was given in full, and [unknown] is true when a part of it was given with an unknown outcome.
         */
        data class Given(val left: PendingPrize?, val unknown: Boolean) : RowEnd
    }

    /** What a task on the player's thread returned. */
    private class Ran<T>(val value: T)

    /**
     * The claim [claimId] of the pending prize row [entry] of [player], which records the start of each part through
     * [StorageService.startPendingClaim] before it gives the part.
     */
    private inner class RowClaim(val player: Player, val claimId: String, val entry: PendingPrize) {
        /** The pending prize for a log line. */
        val where = "pending prize '${entry.prizeId}' of crate '${entry.crateId}' to ${player.name}"

        /** The winner the placeholders of the pending prize are filled in for. */
        val winner = RewardWinner(player.uniqueId, player.name, entry.crateId)

        /** Whether a part was given with an unknown outcome. */
        var unknown = false

        private var started = false
        private var stopped: Start? = null

        /**
         * Records that [part] starts with [owed] still owed. False when the start is not stored or the claim is
         * cancelled, which a failed write logs; the row then gives no further part.
         */
        suspend fun begin(owed: PendingPrize, part: ClaimPart): Boolean {
            val result = if (currentCoroutineContext().isActive) {
                withContext(NonCancellable) { start(owed.copy(outcomeUnknown = entry.outcomeUnknown || unknown), part) }
            } else {
                Start.NOT_STORED
            }
            if (result == Start.STARTED) {
                started = true
                return true
            }
            stopped = result
            return false
        }

        private suspend fun start(owed: PendingPrize, part: ClaimPart): Start = try {
            storage.startPendingClaim(player.uniqueId, claimId, owed, part)
            Start.STARTED
        } catch (_: PendingPrizeTakenException) {
            Start.RELEASED
        } catch (failure: Exception) {
            LogUtil.error(
                "claim",
                "Could not record the start of the claim of ${describe(owed)} for ${player.name}; it stays pending",
                failure,
            )
            Start.NOT_STORED
        }

        /**
         * What [task] returns, run in one task on the player's thread, or null when that task did not run or threw,
         * having then given nothing. Only a failure other than [EntityUnavailableException] or [CancellationException]
         * is logged.
         */
        suspend fun <T> onPlayerThread(task: () -> T): Ran<T>? = try {
            Ran(dispatcher.runForPlayer(player) { task() })
        } catch (failure: Exception) {
            if (failure !is EntityUnavailableException && failure !is CancellationException) {
                LogUtil.error("claim", "Failed to deliver $where; kept pending", failure)
            }
            null
        }

        /** How the row ended with [left] still owed, or null when nothing is. */
        fun end(left: PendingPrize?): RowEnd = when {
            stopped == Start.RELEASED -> RowEnd.Released
            !started -> RowEnd.Unstarted
            else -> RowEnd.Given(left, unknown)
        }
    }

    /**
     * Gives what the snapshot of the pending prize of [row] holds, part by part: its items, messages, broadcast and
     * commands.
     */
    private suspend fun claimSnapshot(row: RowClaim): RowEnd {
        val entry = row.entry
        val player = row.player
        val winner = row.winner
        var owed = requireNotNull(entry.snapshot)
        if (owed.isEmpty()) return RowEnd.Given(left = null, unknown = false)
        val left = { if (owed.isEmpty()) null else entry.copy(snapshot = owed) }

        if (owed.items.isNotEmpty()) {
            if (!row.begin(entry.copy(snapshot = owed), ClaimPart.ITEMS)) return row.end(left())
            val giving = owed
            val given = row.onPlayerThread {
                PrizeDelivery.giveSnapshotItems(player, entry.prizeId, giving, winner).also { saveData(player, row.where) }
            } ?: return row.end(left())
            owed = owed.copy(items = snapshotItemsLeft(row, giving.items, given.value))
        }

        if (owed.messages.isNotEmpty()) {
            if (!row.begin(entry.copy(snapshot = owed), ClaimPart.MESSAGES)) return row.end(left())
            val messages = owed.messages
            val sent = row.onPlayerThread {
                runCatching { messages.forEach { sendMessage(player, it, winner) } }.exceptionOrNull()
            } ?: return row.end(left())
            sent.value?.let { failure ->
                row.unknown = true
                LogUtil.error(
                    "claim",
                    "Sending the messages of ${row.where} failed, so which of them were sent is not known; they are " +
                        "not sent again",
                    failure,
                )
            }
            owed = owed.copy(messages = emptyList())
        }

        owed.broadcast?.let { broadcast ->
            if (!row.begin(entry.copy(snapshot = owed), ClaimPart.BROADCAST)) return row.end(left())
            val sent = row.onPlayerThread {
                runCatching { sendBroadcast(player, broadcast, winner) }.exceptionOrNull()
            } ?: return row.end(left())
            sent.value?.let { failure ->
                row.unknown = true
                LogUtil.error(
                    "claim",
                    "Sending the broadcast of ${row.where} failed, so whether it was sent is not known; it is not sent " +
                        "again",
                    failure,
                )
            }
            owed = owed.copy(broadcast = null)
        }

        var number = 0
        while (owed.commands.isNotEmpty()) {
            if (!row.begin(entry.copy(snapshot = owed), ClaimPart.COMMAND)) return row.end(left())
            val command = owed.commands.first()
            number++
            val outcome = row.onPlayerThread { PrizeDelivery.runCommands(player, listOf(command), winner).single() }
                ?: return row.end(left())
            if (commandDone(row, outcome.value, "Reward command $number", command)) {
                owed = owed.copy(commands = owed.commands.drop(1))
            }
            if (outcome.value != CommandOutcome.Ran) break
        }
        return row.end(left())
    }

    /**
     * Gives what the pending prize of [row], one without a snapshot, still owes of [prize], part by part: its items,
     * then each command.
     */
    private suspend fun claimParts(row: RowClaim, prize: Prize): RowEnd {
        val entry = row.entry
        val player = row.player
        val winner = row.winner
        val whole = entry.remaining ?: PendingParts.whole(prize.items.size, prize.commands.size)
        var owed = whole
        if (owed.isEmpty()) return RowEnd.Given(left = null, unknown = false)
        val left = {
            when {
                owed.isEmpty() -> null
                owed == whole -> entry
                else -> entry.copy(remaining = owed)
            }
        }

        if (owed.items.isNotEmpty()) {
            if (!row.begin(entry.copy(remaining = owed), ClaimPart.ITEMS)) return row.end(left())
            val giving = owed.items
            val given = row.onPlayerThread {
                PrizeDelivery.giveItems(player, prize, giving, winner).also { saveData(player, row.where) }
            } ?: return row.end(left())
            owed = owed.copy(items = partsItemsLeft(row, giving, given.value))
        }

        while (owed.commands.isNotEmpty()) {
            if (!row.begin(entry.copy(remaining = owed), ClaimPart.COMMAND)) return row.end(left())
            val index = owed.commands.first()
            val outcome = row.onPlayerThread { PrizeDelivery.runCommands(player, prize, listOf(index), winner).single() }
                ?: return row.end(left())
            if (commandDone(row, outcome.value, "Reward command ${index + 1}", prize.commands.getOrNull(index))) {
                owed = owed.copy(commands = owed.commands.drop(1))
            }
            if (outcome.value != CommandOutcome.Ran) break
        }
        return row.end(left())
    }

    /**
     * What is still owed of [owed], the items of a pending prize without a snapshot, after [outcomes]. An item whose
     * adding threw is no longer owed and marks [row] unknown.
     */
    private fun partsItemsLeft(row: RowClaim, owed: Map<Int, Int?>, outcomes: Map<Int, ItemOutcome>): Map<Int, Int?> {
        val itemsLeft = mutableMapOf<Int, Int?>()
        for ((index, outcome) in outcomes) {
            when (outcome) {
                is ItemOutcome.Placed -> when {
                    outcome.left == 0 -> Unit
                    outcome.given == 0 -> itemsLeft[index] = owed[index]
                    else -> itemsLeft[index] = outcome.left
                }

                is ItemOutcome.Invalid -> {
                    itemsLeft[index] = owed[index]
                    LogUtil.error("claim", "Could not build item ${index + 1} of ${row.where}; kept pending", outcome.failure)
                }

                is ItemOutcome.Unknown -> itemUnknown(row, index, outcome)
            }
        }
        return itemsLeft
    }

    /**
     * What is still owed of [owed], the items of a snapshot, after [outcomes]. An item whose adding threw is no longer
     * owed and marks [row] unknown.
     */
    private fun snapshotItemsLeft(row: RowClaim, owed: List<SnapshotItem>, outcomes: Map<Int, ItemOutcome>): List<SnapshotItem> {
        val itemsLeft = mutableListOf<SnapshotItem>()
        for ((index, outcome) in outcomes) {
            val item = owed[index]
            when (outcome) {
                is ItemOutcome.Placed -> when {
                    outcome.left == 0 -> Unit
                    outcome.given == 0 -> itemsLeft += item
                    else -> itemsLeft += leftOf(item, outcome)
                }

                is ItemOutcome.Invalid -> {
                    itemsLeft += item
                    LogUtil.error("claim", "Could not build item ${index + 1} of ${row.where}; kept pending", outcome.failure)
                }

                is ItemOutcome.Unknown -> itemUnknown(row, index, outcome)
            }
        }
        return itemsLeft
    }

    private fun itemUnknown(row: RowClaim, index: Int, outcome: ItemOutcome.Unknown) {
        row.unknown = true
        LogUtil.error(
            "claim",
            "Adding item ${index + 1} of ${row.where} to the inventory failed, so how much of it was given is not " +
                "known; it is no longer pending. Check the inventory of the player",
            outcome.failure,
        )
    }

    /**
     * What is still owed of [owed] after [outcome] gave part of it: the same item for the number left. An item that
     * was built at the claim keeps the encoded unit of what did not fit, with its placeholders filled in, when there is
     * one.
     */
    private fun leftOf(owed: SnapshotItem, outcome: ItemOutcome.Placed): SnapshotItem = when (owed) {
        is SnapshotItem.Stack -> owed.copy(amount = outcome.left)
        is SnapshotItem.Unbuilt -> outcome.leftover?.let { SnapshotItem.Stack(it, outcome.left, filled = true) }
            ?: owed.copy(amount = outcome.left)
    }

    /**
     * Whether the owed reward command [command], named [label] in the log, is done after [outcome]: it ran, or it
     * threw, which is logged and marks [row] unknown, since it may have taken effect, and it is never run again. One
     * that did not run is logged and stays owed. The commands after one that did not run or threw stay owed.
     */
    private fun commandDone(row: RowClaim, outcome: CommandOutcome, label: String, command: String?): Boolean =
        when (outcome) {
            CommandOutcome.Ran -> true

            CommandOutcome.NotRun -> {
                LogUtil.error(
                    "claim",
                    "$label of ${row.where} did not run; it and the commands after it are kept pending",
                    IllegalStateException("Command delivery failed for '$command'"),
                )
                false
            }

            is CommandOutcome.Unknown -> {
                row.unknown = true
                LogUtil.error(
                    "claim",
                    "$label of ${row.where} threw, so whether it took effect is not known; it is not run again",
                    outcome.failure,
                )
                true
            }
        }

    /** [entry] for a log line that staff can give it from. */
    private fun describe(entry: PendingPrize): String =
        "prize '${entry.prizeId}' of crate '${entry.crateId}'" +
            (entry.snapshot?.let { " giving ${SnapshotJson.write(it)}" } ?: "") +
            (entry.remaining?.let { " owing ${PendingJson.write(it)}" } ?: "")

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
