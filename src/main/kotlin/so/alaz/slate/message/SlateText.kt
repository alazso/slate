package so.alaz.slate.message

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.minimessage.MiniMessage
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.taffy.platform.LegacyText

/**
 * Renders MiniMessage that is not a message of the locale files through the [SlateMessages] of the enabled Slate, or
 * as MiniMessage alone, without PlaceholderAPI, while Slate is not enabled.
 */
object SlateText {
    private val miniMessage = MiniMessage.miniMessage()

    /** Renders [input], text the owner wrote such as a crate, prize or item name, for no viewer. */
    fun owner(input: String): Component = SlateAPI.messages()?.renderOwnerText(input) ?: fallback(input)

    /** Renders [input], text the owner wrote, for [viewer]. Belongs on the thread that owns [viewer]. */
    fun owner(input: String, viewer: Player): Component =
        SlateAPI.messages()?.renderOwnerText(input, viewer) ?: fallback(input)

    /**
     * Renders [template], MiniMessage written in Slate's code, with [values] supplied as [SlateMessages] describes, for
     * no viewer. No PlaceholderAPI placeholder of [template] is filled in.
     */
    fun code(template: String, values: Map<String, Any?> = emptyMap()): Component =
        SlateAPI.messages()?.renderCode(template, values)
            ?: miniMessage.deserialize(
                LegacyText.sectionToMiniMessage(template),
                *SlateMessages.resolvers(values, ::fallback),
            )

    /** [input] with every MiniMessage tag removed. */
    fun stripTags(input: String): String = miniMessage.stripTags(input)

    private fun fallback(input: String): Component = miniMessage.deserialize(LegacyText.sectionToMiniMessage(input))
}
