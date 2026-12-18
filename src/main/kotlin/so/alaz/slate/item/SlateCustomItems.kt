package so.alaz.slate.item

import java.util.EnumSet
import org.bukkit.plugin.Plugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.platform.ErrorReports

/**
 * The Taffy [CustomItems] Slate builds custom items with. It holds none before [detect] and after [close], and a
 * build then misses with [CustomItems.Built.Reason.PLUGIN_OFF].
 */
object SlateCustomItems {
    @Volatile
    private var current: CustomItems? = null

    /**
     * Closes the [CustomItems] held, then detects every [CustomItemPlugin] for [owner] and holds the result. Call on
     * the server thread while [owner] is enabled.
     *
     * [onItemsLoaded] runs each time a plugin finishes loading or reloading its items, inside the event that plugin
     * fires and on the thread it fires it on, until the next [detect] or [close]. It hands its work on to another
     * thread and builds nothing itself. A plugin that had loaded its items before this call is not announced until
     * its next reload.
     */
    @Synchronized
    fun detect(owner: Plugin, errors: ErrorReports, onItemsLoaded: (CustomItemPlugin) -> Unit = {}) {
        close()
        current = CustomItems.detect(owner, errors, EnumSet.allOf(CustomItemPlugin::class.java)) { plugin ->
            onItemsLoaded(plugin)
        }
    }

    /** Holds [items] in place of the [CustomItems] held, without closing either. */
    @Synchronized
    internal fun hold(items: CustomItems?) {
        current = items
    }

    /** Unregisters the listeners of the [CustomItems] held and holds none. A second call does nothing. */
    @Synchronized
    fun close() {
        val held = current ?: return
        current = null
        held.close()
    }

    /**
     * Builds the item [reference] names. The item plugin runs on the calling thread, so call on the thread that owns
     * the item. [CustomItems.build] logs and reports an item plugin that throws, and misses with
     * [CustomItems.Built.Reason.FAILED]. A throw from [CustomItems.build] itself is logged and reported under
     * `hook.<key>`, such as `hook.nexo`, and also misses with [CustomItems.Built.Reason.FAILED].
     */
    fun build(reference: CustomItemReference): CustomItems.Built {
        val items = current ?: return CustomItems.Built(null, CustomItems.Built.Reason.PLUGIN_OFF)
        return try {
            items.build(reference.text)
        } catch (failure: Exception) {
            failed(reference, failure)
        } catch (failure: LinkageError) {
            failed(reference, failure)
        }
    }

    private fun failed(reference: CustomItemReference, failure: Throwable): CustomItems.Built {
        LogUtil.error(
            "hook.${reference.plugin.key()}",
            "${reference.plugin.plugin()} failed to build ${reference.text}",
            failure,
        )
        return CustomItems.Built(null, CustomItems.Built.Reason.FAILED)
    }

    /**
     * Whether [plugin] has its integration on, is enabled and is still loading its items, so that a build of its items
     * misses with [CustomItems.Built.Reason.NOT_READY]. False before [detect], after [close], and when reading the
     * state throws, which is logged and reported under `hook.<key>`.
     */
    fun loading(plugin: CustomItemPlugin): Boolean =
        try {
            statuses().any { it.plugin() == plugin.plugin() && it.state() == HookState.LOADING }
        } catch (failure: Exception) {
            LogUtil.error("hook.${plugin.key()}", "Failed to read whether ${plugin.plugin()} is loading its items", failure)
            false
        }

    /** The state of every [CustomItemPlugin] now, or none before [detect] and after [close]. */
    fun statuses(): List<HookStatus> = current?.statuses().orEmpty()
}
