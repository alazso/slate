package so.alaz.slate.listener

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.display.DisplayService
import so.alaz.slate.util.LogUtil

/**
 * Attaches the anchors of a world when it loads and detaches them when it unloads. Anchors are stored and cached by
 * world key, so the anchors of a world that is not loaded, such as one Multiverse loads after Slate, stay kept for it.
 *
 * When a world loads, the cached anchors of its key are read again from storage in [scope], so the anchored blocks
 * that a server sharing the database stored there are protected and open their crates, and the display of each anchor
 * attaches through [DisplayService.reconcileWorld]. When a world unloads, its displays detach through
 * [DisplayService.detachWorld], so the next load of a world of that key draws each display once. The cached anchors
 * of a world that unloads stay, so its blocks are protected and its crates open from the moment it loads again.
 *
 * Both handlers run on the thread that loads or unloads the world.
 */
class AnchorWorldListener(
    private val anchors: AnchorService,
    private val displays: DisplayService,
    private val scope: CoroutineScope,
) : Listener {
    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldLoad(event: WorldLoadEvent) {
        val worldKey = event.world.key.asString()
        scope.launch {
            try {
                anchors.warmWorld(worldKey)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                LogUtil.error("anchor.cache", "Could not read the anchors of world $worldKey from storage", failure)
            }
        }
        displays.reconcileWorld(event.world)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onWorldUnload(event: WorldUnloadEvent) {
        displays.detachWorld(event.world)
    }
}
