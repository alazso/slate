package so.alaz.slate.placeholder

import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent

/**
 * Drops the placeholder values of a player who quits, through [PlaceholderResolverService.forget]: once during the
 * [PlayerQuitEvent], and again in the task passed to [later], which drops the values requested while the event ran.
 */
class PlaceholderQuitListener(
    private val placeholders: PlaceholderResolverService,
    private val later: (Runnable) -> Unit,
) : Listener {
    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val id = event.player.uniqueId
        placeholders.forget(id)
        later(Runnable { placeholders.forget(id) })
    }
}
