package so.alaz.slate.item

import java.util.EnumSet
import org.bukkit.plugin.Plugin
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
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
     */
    @Synchronized
    fun detect(owner: Plugin, errors: ErrorReports) {
        close()
        current = CustomItems.detect(owner, errors, EnumSet.allOf(CustomItemPlugin::class.java))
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
     * the item.
     */
    fun build(reference: CustomItemReference): CustomItems.Built =
        current?.build(reference.text) ?: CustomItems.Built(null, CustomItems.Built.Reason.PLUGIN_OFF)

    /** The state of every [CustomItemPlugin] now, or none before [detect] and after [close]. */
    fun statuses(): List<HookStatus> = current?.statuses().orEmpty()
}
