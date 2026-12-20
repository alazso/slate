package so.alaz.slate.player

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.util.LogUtil

/**
 * Offers a joining player who may claim, and has pending prizes, to claim them. [pendingCount] counts the pending
 * prizes of a player in a coroutine of [scope], and [offer] is then given the player and that count when it is above
 * 0; it may be called on any thread.
 */
internal class PendingClaimOffer(
    private val scope: CoroutineScope,
    private val pendingCount: suspend (UUID) -> Int,
    private val offer: (Player, Int) -> Unit,
) : Listener {
    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val player = event.player
        if (!player.hasPermission(SlatePermissions.PLAYER_CLAIM)) return
        scope.launch {
            val count = try {
                pendingCount(player.uniqueId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                LogUtil.error("claim", "Could not count the pending prizes of ${player.name} when they joined", failure)
                return@launch
            }
            if (count > 0) offer(player, count)
        }
    }
}
