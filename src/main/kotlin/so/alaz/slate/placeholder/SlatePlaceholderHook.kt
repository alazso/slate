package so.alaz.slate.placeholder

import java.lang.reflect.InvocationTargetException
import org.bukkit.plugin.Plugin
import so.alaz.slate.SlatePlugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus

/**
 * Registers [SlatePlaceholderExpansion] with PlaceholderAPI and keeps the outcome as a [HookStatus] of plugin
 * [PLUGIN]. The expansion is registered with PlaceholderAPI directly, not through Taffy, so Slate builds the status
 * itself, following the contract of [HookStatus]: a version with every state but [HookState.NOT_INSTALLED] and
 * [HookState.NOT_ENABLED], and a reason with every [HookState.FAILED].
 *
 * The expansion class is loaded by name, so this class links no PlaceholderAPI class and loads without PlaceholderAPI
 * installed.
 */
class SlatePlaceholderHook {
    @Volatile
    private var registered: HookStatus? = null

    @Volatile
    private var installed: () -> Plugin? = { null }

    @Volatile
    private var expansion: Any? = null

    /** Registers the expansion for [owner]. Call on the server thread while [owner] is enabled. */
    fun register(owner: SlatePlugin) {
        val plugins = owner.server.pluginManager
        register(
            installed = { plugins.getPlugin(PLUGIN) },
            create = { Class.forName(EXPANSION).getConstructor(SlatePlugin::class.java).newInstance(owner) },
            registerWithApi = { created -> created.javaClass.getMethod("register").invoke(created) as? Boolean ?: false },
        )
    }

    /**
     * Registers the expansion [create] gives through [registerWithApi] when [installed] gives an enabled
     * PlaceholderAPI, and holds the outcome. A failure to create or register the expansion is logged and reported
     * under `placeholder`.
     */
    internal fun register(installed: () -> Plugin?, create: () -> Any, registerWithApi: (Any) -> Boolean) {
        this.installed = installed
        val plugin = installed()
        registered = when {
            plugin == null -> HookStatus(PLUGIN, HookState.NOT_INSTALLED, null, null)
            !plugin.isEnabled -> HookStatus(PLUGIN, HookState.NOT_ENABLED, null, null)
            else -> registerExpansion(plugin.pluginMeta.version, create, registerWithApi)
        }
    }

    private fun registerExpansion(version: String, create: () -> Any, registerWithApi: (Any) -> Boolean): HookStatus {
        val created = try {
            create()
        } catch (failure: Exception) {
            return failed(version, "load", failure)
        } catch (failure: LinkageError) {
            return failed(version, "load", failure)
        }
        val accepted = try {
            registerWithApi(created)
        } catch (failure: Exception) {
            return failed(version, "register", failure)
        } catch (failure: LinkageError) {
            return failed(version, "register", failure)
        }
        if (!accepted) {
            LogUtil.warn("PlaceholderAPI refused to register the %slate_*% placeholders")
            return HookStatus(PLUGIN, HookState.FAILED, version, REFUSED)
        }
        expansion = created
        return HookStatus(PLUGIN, HookState.ON, version, null)
    }

    private fun failed(version: String, step: String, thrown: Throwable): HookStatus {
        val failure = (thrown as? InvocationTargetException)?.targetException ?: thrown
        LogUtil.error(SOURCE, "Could not $step the %slate_*% placeholders with PlaceholderAPI", failure)
        return HookStatus(
            PLUGIN,
            HookState.FAILED,
            version,
            "Slate could not $step its %slate_*% placeholders ($failure). The full error is in the server log.",
        )
    }

    /**
     * The state of PlaceholderAPI now, or null before [register]. A registration that was on reads
     * [HookState.NOT_ENABLED] while PlaceholderAPI is not enabled. May be called from any thread.
     */
    fun status(): HookStatus? {
        val held = registered ?: return null
        if (held.state() != HookState.ON || installed()?.isEnabled == true) return held
        return HookStatus(PLUGIN, HookState.NOT_ENABLED, null, null)
    }

    /** Unregisters the expansion when one is registered. A second call does nothing. */
    fun unregister() {
        val held = expansion ?: return
        expansion = null
        held.javaClass.getMethod("unregister").invoke(held)
    }

    companion object {
        const val PLUGIN = "PlaceholderAPI"
        private const val SOURCE = "placeholder"
        private const val EXPANSION = "so.alaz.slate.placeholder.SlatePlaceholderExpansion"
        private const val REFUSED =
            "PlaceholderAPI refused to register Slate's %slate_*% placeholders, so they are not filled in."
    }
}
