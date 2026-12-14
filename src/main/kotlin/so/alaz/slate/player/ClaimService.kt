package so.alaz.slate.player

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.Prize
import so.alaz.slate.opening.InventoryFullException
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.InventoryFit
import so.alaz.taffy.platform.TaskGate

class ClaimService(
    private val storage: StorageService,
    private val crateManager: CrateManager,
    private val dispatcher: Dispatcher,
) {
    private val claims = TaskGate()

    /**
     * Delivers [player]'s pending prizes and keeps the ones that fail pending. A prize whose item stacks do not all fit
     * in the player's inventory gives no item, runs no command and stays pending. Storage is rewritten only when at
     * least one prize was delivered. A claim cancelled while it runs gives no further prize and still removes the ones
     * it gave from storage, so no prize is both given and kept pending. Returns an empty summary, and touches nothing,
     * once [close] has begun.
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
        for (entry in pending) {
            val crate = crateManager.byId(entry.crateId)
            val prize = crate?.prizes?.firstOrNull { it.id == entry.prizeId }
            if (prize == null) {
                remaining += entry
                continue
            }
            val failure = runCatching { deliverPrize(player, prize) }.exceptionOrNull()
            if (failure == null) {
                delivered++
                continue
            }
            remaining += entry
            if (failure !is InventoryFullException &&
                failure !is EntityUnavailableException &&
                failure !is CancellationException
            ) {
                LogUtil.error(
                    "claim",
                    "Failed to deliver pending prize '${prize.id}' of crate '${entry.crateId}' to ${player.name}; kept pending",
                    failure,
                )
            }
        }

        // A prize given before the claim was cancelled is still removed from the pending prizes.
        withContext(NonCancellable) {
            if (delivered > 0) {
                storage.clearPendingPrizes(player.uniqueId)
                for (entry in remaining) {
                    storage.addPendingPrize(player.uniqueId, entry.crateId, entry.prizeId)
                }
            }
        }
        return ClaimSummary(total = pending.size, delivered = delivered, remaining = remaining.size)
    }

    private suspend fun deliverPrize(player: Player, prize: Prize) {
        dispatcher.runForPlayer(player) {
            val stacks = prize.items.flatMap { item ->
                ItemUtil.expandPrizeItem(item)
                    ?: throw IllegalStateException("Invalid prize item '${item.material}' in prize '${prize.id}'")
            }
            if (stacks.isNotEmpty()) {
                val inventory = player.inventory
                if (!InventoryFit.fits(inventory.storageContents, inventory.maxStackSize, stacks)) {
                    throw InventoryFullException(prize.id)
                }
                val overflow = inventory.addItem(*stacks.toTypedArray())
                if (overflow.isNotEmpty()) {
                    throw InventoryFullException(prize.id)
                }
            }

            for (command in prize.commands) {
                val prepared = command.replace("%player%", player.name)
                check(Bukkit.dispatchCommand(Bukkit.getConsoleSender(), prepared)) {
                    "Command delivery failed for '$command'"
                }
            }
        }
    }
}

data class ClaimSummary(
    val total: Int,
    val delivered: Int,
    val remaining: Int,
)
