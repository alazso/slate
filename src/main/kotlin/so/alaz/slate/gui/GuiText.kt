package so.alaz.slate.gui

import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.taffy.platform.EntityUnavailableException

/**
 * Menu text from the locale files, rendered through the [SlateMessages] of the enabled Slate.
 *
 * Values are supplied as [SlateMessages] describes. A function that takes a viewer belongs on the thread that owns
 * the viewer, which [forViewer] moves to; with a null viewer it renders for no viewer. While Slate is not enabled,
 * a message renders as its key.
 */
object GuiText {
    fun component(key: String, values: Map<String, Any?> = emptyMap()): Component =
        SlateAPI.messages()?.render(key, values) ?: Component.text(key)

    fun component(viewer: Player?, key: String, values: Map<String, Any?> = emptyMap()): Component {
        if (viewer == null) return component(key, values)
        return SlateAPI.messages()?.render(viewer, key, values) ?: Component.text(key)
    }

    /**
     * The message under [key] rendered for [player], who may be offline, as [SlateMessages.render] does for an
     * [OfflinePlayer], or for no viewer when [player] is null.
     */
    fun component(player: OfflinePlayer?, key: String, values: Map<String, Any?> = emptyMap()): Component {
        if (player == null) return component(key, values)
        return SlateAPI.messages()?.render(player, key, values) ?: Component.text(key)
    }

    /** The template under [key], with nothing filled in, or [key] while Slate is not enabled. */
    fun template(key: String): String = SlateAPI.messages()?.template(key) ?: key

    /** Renders [template], a message template, for no viewer. */
    fun render(template: String, values: Map<String, Any?> = emptyMap()): Component =
        SlateAPI.messages()?.renderTemplate(template, values) ?: Component.text(template)

    /** The message under [key] as one component per line. An empty message has no lines. */
    fun lore(key: String, values: Map<String, Any?> = emptyMap()): List<Component> =
        SlateAPI.messages()?.lines(key, values) ?: listOf(Component.text(key))

    fun lore(viewer: Player?, key: String, values: Map<String, Any?> = emptyMap()): List<Component> {
        if (viewer == null) return lore(key, values)
        return SlateAPI.messages()?.lines(viewer, key, values) ?: listOf(Component.text(key))
    }

    /** The message under [key] as [lore] gives it, rendered for [player] as the [component] for an [OfflinePlayer]. */
    fun lore(player: OfflinePlayer?, key: String, values: Map<String, Any?> = emptyMap()): List<Component> {
        if (player == null) return lore(key, values)
        return SlateAPI.messages()?.lines(player, key, values) ?: listOf(Component.text(key))
    }

    /**
     * Runs [render] with [player] on the thread that owns [player] and returns what it returns. Runs it at once with
     * [player] when the calling thread owns [player] or Slate is not enabled, and on the calling thread with null when
     * the player is gone or Slate is disabling.
     */
    suspend fun <T> forViewer(player: Player, render: (Player?) -> T): T {
        val scheduler = SlateAPI.scheduler() ?: return render(player)
        if (Bukkit.isOwnedByCurrentRegion(player)) return render(player)
        return try {
            scheduler.runForPlayer(player) { render(player) }
        } catch (_: EntityUnavailableException) {
            render(null)
        }
    }
}

/** The title of a menu: a message of the locale files or a template written in Slate's code, with its values. */
class GuiTitle private constructor(
    private val key: String?,
    private val template: String?,
    private val values: () -> Map<String, Any?>,
) {
    /** Renders the title for [viewer], or for no viewer when [viewer] is null. Belongs on the thread that owns [viewer]. */
    fun render(viewer: Player?): Component {
        val messages = SlateAPI.messages() ?: return Component.text(key ?: template.orEmpty())
        val resolved = key?.let(messages::template) ?: template.orEmpty()
        return messages.renderMenuTitle(viewer, resolved, values())
    }

    companion object {
        /** The title under [key] of the locale files. */
        fun message(key: String, values: Map<String, Any?> = emptyMap()): GuiTitle = GuiTitle(key, null) { values }

        /** The title under [key] of the locale files, with the values [values] gives each time the title renders. */
        fun message(key: String, values: () -> Map<String, Any?>): GuiTitle = GuiTitle(key, null, values)

        /** [template], MiniMessage written in Slate's code. */
        fun template(template: String, values: Map<String, Any?> = emptyMap()): GuiTitle =
            GuiTitle(null, template) { values }
    }
}
