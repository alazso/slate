package so.alaz.slate.item

import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin

/**
 * What Slate does once a custom item plugin has loaded or reloaded its items: [recheck] checks again the items of the
 * crates that use the plugin and gives their ids, [redraw] redraws the open previews of those crates, and
 * [deliverQueued] delivers the queued physical key gives of the online players, such as those queued while the plugin
 * was loading.
 *
 * [itemsLoaded] is the callback of [SlateCustomItems.detect]. It runs on the thread the item plugin fires its event
 * on, so it only hands the work to [runGlobal], which runs it on the global region thread.
 */
class ItemPluginLoads(
    private val runGlobal: (Runnable) -> Boolean,
    private val recheck: (CustomItemPlugin) -> Set<String>,
    private val redraw: (Set<String>) -> Unit,
    private val deliverQueued: () -> Unit,
) {
    fun itemsLoaded(plugin: CustomItemPlugin) {
        runGlobal(Runnable { refresh(plugin) })
    }

    /**
     * Rechecks, redraws and delivers for [plugin] on the calling thread. A step that throws is logged and reported
     * under [SOURCE], and the next step still runs.
     */
    internal fun refresh(plugin: CustomItemPlugin) {
        val crateIds = step(plugin, "check the crate items") { recheck(plugin) }.orEmpty()
        if (crateIds.isNotEmpty()) step(plugin, "redraw the previews") { redraw(crateIds) }
        step(plugin, "give the queued physical keys") { deliverQueued() }
    }

    private fun <T> step(plugin: CustomItemPlugin, what: String, run: () -> T): T? =
        try {
            run()
        } catch (failure: Exception) {
            LogUtil.error(SOURCE, "Failed to $what after ${plugin.plugin()} loaded its items", failure)
            null
        }

    private companion object {
        const val SOURCE = "items.loaded"
    }
}
