package so.alaz.slate.message

import java.io.InputStream
import java.nio.file.Path
import java.util.Locale
import java.util.logging.Logger
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.StyleBuilderApplicable
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import so.alaz.slate.config.PluginConfig
import so.alaz.taffy.gui.TextSource
import so.alaz.taffy.platform.Messages
import so.alaz.taffy.platform.Text

/**
 * A value that a template inserts as text the owner wrote, such as the name of a crate or a prize. It is rendered as
 * MiniMessage, with its PlaceholderAPI placeholders filled in, before it is inserted.
 */
data class OwnerText(val miniMessage: String)

/**
 * Slate's player-facing text: the messages of the `locales` folder, read through Taffy's [Messages], and every other
 * MiniMessage text, rendered through Taffy's [Text].
 *
 * A message names a supplied value as `{name}` in any letter case. A value is inserted by its type: a [Component] as
 * it is, an [OwnerText] as the component it renders to, a style such as a
 * [net.kyori.adventure.text.format.TextColor] as a tag `<name>` that applies it, and any other value as plain text, so
 * a tag in a player name, in typed input or in an error is shown as written. An [OwnerText] is rendered for the
 * player the template is rendered for, or for no player when the template has none, and a tag it leaves open applies
 * to it alone.
 *
 * PlaceholderAPI placeholders are filled in once in the template and once in each [OwnerText], never in any other
 * value. A MiniMessage tag in what a placeholder returns is shown as written, and only its section-sign color and
 * format codes apply. With [PluginConfig.formatPlaceholderOutput], the color, decoration, gradient, rainbow and reset
 * tags in that output are read in hologram lines and menu titles, an [OwnerText] inserted into a menu title included,
 * and nowhere else.
 *
 * A render with a viewer asks PlaceholderAPI for that player and belongs on the thread that owns the player; [send],
 * [sendTemplate] and [sendActionBar] move there themselves. A render for an [OfflinePlayer], such as the owner of a
 * pending prize, asks PlaceholderAPI for that player, and belongs on the thread that owns the player when it is a
 * [Player]. A render without a viewer asks PlaceholderAPI for no player and may be called from any thread.
 * [renderCode] fills in no placeholder of its template.
 */
class SlateMessages private constructor(
    initial: Messages,
    private val text: Text,
    private val config: () -> PluginConfig,
    private val onPlayerThread: (Player, () -> Unit) -> Unit,
    private val loader: (String) -> Messages,
    private val everyone: () -> Audience,
) {
    @Volatile
    private var messages: Messages = initial

    private val formattedText: Text = text.withPlaceholderFormatting()

    /**
     * Sends the message under [key] to [sender]. To a player it is sent as [Messages.send] sends it: as chat with
     * `broadcast-prefix` in front, or as the delivery section the locale file writes for it. To a sender that is not a
     * player, the text [template] gives for [key] is sent as chat with `broadcast-prefix` in front, rendered for no
     * viewer, and no delivery section is read. An empty message sends nothing.
     */
    fun send(sender: CommandSender, key: String, values: Map<String, Any?> = emptyMap()) {
        if (sender is Player) {
            onPlayerThread(sender) { messages.send(text, sender, key, *resolvers(values, text, sender)) }
        } else {
            sendGlobal(sender, config().broadcastPrefix, template(key), values)
        }
    }

    /**
     * Sends [template], MiniMessage written in Slate's code or by the owner, to [sender] as chat, with
     * `broadcast-prefix` in front when [withPrefix] is set. An empty template sends nothing.
     */
    fun sendTemplate(
        sender: CommandSender,
        template: String,
        values: Map<String, Any?> = emptyMap(),
        withPrefix: Boolean = false,
    ) {
        val prefix = if (withPrefix) config().broadcastPrefix else ""
        if (sender is Player) {
            if (template.isEmpty()) return
            onPlayerThread(sender) {
                sender.sendMessage(text.render(prefix + template, sender, *resolvers(values, text, sender)))
            }
        } else {
            sendGlobal(sender, prefix, template, values)
        }
    }

    /**
     * Renders [template], a broadcast the owner wrote, with `broadcast-prefix` in front and [values] supplied as this
     * class describes, its PlaceholderAPI placeholders filled in for [winner], and sends it to every player online
     * and the console. An empty template sends nothing. Belongs on the thread that owns [winner]; the sending itself
     * is chat, which Paper and Folia take from any thread.
     */
    fun broadcast(winner: Player, template: String, values: Map<String, Any?> = emptyMap()) {
        if (template.isEmpty()) return
        val rendered = text.render(config().broadcastPrefix + template, winner, *resolvers(values, text, winner))
        everyone().sendMessage(rendered)
    }

    /**
     * What PlaceholderAPI gives for [placeholder], one placeholder such as `%vault_eco_balance%`, for [player], or
     * [placeholder] unchanged when PlaceholderAPI is absent or does not resolve it. The result is returned as
     * PlaceholderAPI gave it, section-sign codes and MiniMessage tags included. Belongs on the thread that owns
     * [player] when it is a [Player].
     */
    fun placeholder(placeholder: String, player: OfflinePlayer): String = text.resolve(placeholder, player)

    /** Shows the message under [key] to [player] as an action bar. An empty message shows nothing. */
    fun sendActionBar(player: Player, key: String, values: Map<String, Any?> = emptyMap()) {
        onPlayerThread(player) { messages.sendActionBar(text, player, key, *resolvers(values, text, player)) }
    }

    /** The template under [key], with nothing filled in, or the marker `<red>missing:<key>` when no file has it. */
    fun template(key: String): String = messages.template(null, key)

    /** Whether a locale file or the bundled English text has a message under [key]. */
    fun has(key: String): Boolean = messages.has(null, key)

    /** Renders the message under [key] for no viewer. */
    fun render(key: String, values: Map<String, Any?> = emptyMap()): Component = renderTemplate(template(key), values)

    /** Renders [template], a message template, for no viewer. */
    fun renderTemplate(template: String, values: Map<String, Any?> = emptyMap()): Component =
        text.renderGlobal(template, *resolvers(values, text, null))

    /** Renders the message under [key] for [viewer]. Belongs on the thread that owns [viewer]. */
    fun render(viewer: Player, key: String, values: Map<String, Any?> = emptyMap()): Component =
        text.render(template(key), viewer, *resolvers(values, text, viewer))

    /**
     * Renders the message under [key] for [player], who may be offline, each [OwnerText] included. A [player] that is
     * a [Player] renders as for that viewer and belongs on the thread that owns it. For any other [player], the
     * PlaceholderAPI expansions run on the calling thread.
     */
    fun render(player: OfflinePlayer, key: String, values: Map<String, Any?> = emptyMap()): Component =
        text.render(template(key), player, *resolvers(values) { owner -> text.render(owner, player) })

    /**
     * Renders the message under [key] for no viewer as one component per line, the lines being split at each line
     * break of the template. An empty message has no lines.
     */
    fun lines(key: String, values: Map<String, Any?> = emptyMap()): List<Component> {
        val resolvers = resolvers(values, text, null)
        return linesOf(template(key)).map { text.renderGlobal(it, *resolvers) }
    }

    /** Renders the message under [key] for [viewer] as [lines] does. Belongs on the thread that owns [viewer]. */
    fun lines(viewer: Player, key: String, values: Map<String, Any?> = emptyMap()): List<Component> {
        val resolvers = resolvers(values, text, viewer)
        return linesOf(template(key)).map { text.render(it, viewer, *resolvers) }
    }

    /**
     * Renders the message under [key] for [player], who may be offline, as [lines] does. Belongs on the thread that
     * owns [player] when it is a [Player], as the [render] for an [OfflinePlayer] does.
     */
    fun lines(player: OfflinePlayer, key: String, values: Map<String, Any?> = emptyMap()): List<Component> {
        val resolvers = resolvers(values) { owner -> text.render(owner, player) }
        return linesOf(template(key)).map { text.render(it, player, *resolvers) }
    }

    /**
     * Renders [template], MiniMessage written in Slate's code, with [values], for no viewer. No PlaceholderAPI
     * placeholder of [template] is filled in.
     */
    fun renderCode(template: String, values: Map<String, Any?> = emptyMap()): Component =
        text.render(template, null as Player?, *resolvers(values, text, null))

    /** Renders [miniMessage], text the owner wrote, for no viewer. */
    fun renderOwnerText(miniMessage: String): Component = text.renderGlobal(miniMessage)

    /** Renders [miniMessage], text the owner wrote, for [viewer]. Belongs on the thread that owns [viewer]. */
    fun renderOwnerText(miniMessage: String, viewer: Player): Component = text.render(miniMessage, viewer)

    /**
     * Renders [template], the title of a menu, for [viewer], or for no viewer when [viewer] is null. Belongs on the
     * thread that owns [viewer].
     */
    fun renderMenuTitle(viewer: Player?, template: String, values: Map<String, Any?> = emptyMap()): Component {
        val renderer = ownerOnlyText()
        val resolvers = resolvers(values, renderer, viewer)
        return if (viewer == null) {
            renderer.renderGlobal(template, *resolvers)
        } else {
            renderer.render(template, viewer, *resolvers)
        }
    }

    /** Renders [line], a hologram line the owner wrote, for no viewer. */
    fun renderHologramLine(line: String): Component = ownerOnlyText().renderGlobal(line)

    /**
     * Reads the locale files again. When the `language` setting has changed since they were read, the messages are
     * loaded anew with it as the default locale.
     */
    fun reload() {
        val language = config().language
        val current = messages
        if (Messages.normalizeLocale(language) == current.defaultLocale()) {
            current.reload()
        } else {
            messages = loader(language)
        }
    }

    /**
     * Appends to `locales/en.yml` every bundled key the file lacks, with its bundled text, and returns the keys added.
     */
    fun addMissingKeys(): List<String> = messages.addMissingKeys()

    /**
     * The messages of the locale files as Taffy's prompts read them, from the messages in effect at each call, so a
     * [reload] applies to them. A message is rendered without PlaceholderAPI, with `broadcast-prefix`, rendered for no
     * viewer, supplied as `{prefix}`, so it carries the prefix only where its template writes `{prefix}`.
     */
    fun textSource(): TextSource = object : TextSource {
        override fun render(locale: Locale, key: String, vararg placeholders: TagResolver): Component =
            messages.render(locale, key, *withPrefix(placeholders))

        override fun has(locale: Locale, key: String): Boolean = messages.has(locale, key)

        override fun lines(locale: Locale, key: String, vararg placeholders: TagResolver): List<Component> =
            messages.lines(locale, key, *withPrefix(placeholders))
    }

    /** [values] after `broadcast-prefix`, rendered for no viewer under the name `prefix`. */
    private fun withPrefix(values: Array<out TagResolver>): Array<TagResolver> =
        arrayOf(Placeholder.component(PREFIX, text.renderGlobal(config().broadcastPrefix)), *values)

    private fun ownerOnlyText(): Text = if (config().formatPlaceholderOutput) formattedText else text

    private fun sendGlobal(sender: CommandSender, prefix: String, template: String, values: Map<String, Any?>) {
        if (template.isEmpty()) return
        sender.sendMessage(text.renderGlobal(prefix + template, *resolvers(values, text, null)))
    }

    /** The values as [resolvers] gives them, each [OwnerText] rendered by [renderer] for [viewer] or for no viewer. */
    private fun resolvers(values: Map<String, Any?>, renderer: Text, viewer: Player?): Array<TagResolver> =
        resolvers(values) { owner ->
            if (viewer == null) renderer.renderGlobal(owner) else renderer.render(owner, viewer)
        }

    companion object {
        /** The folder in the data folder that holds the locale files. */
        const val FOLDER = "locales"

        /** The name [textSource] supplies `broadcast-prefix` under. */
        private const val PREFIX = "prefix"

        /**
         * Loads the locale files of [dataFolder]`/locales`, writing the bundled `en.yml` there when it is absent, with
         * the `language` setting as the default locale and the bundled English text as the last fallback.
         *
         * @param everyone the players online and the console, whom a broadcast reaches
         * @param onPlayerThread runs a task on the thread that owns a player: at once when the calling thread owns
         *     the player, and otherwise on that thread later, or not at all when the player is gone
         */
        fun load(
            dataFolder: Path,
            bundled: () -> InputStream?,
            logger: Logger,
            text: Text,
            config: () -> PluginConfig,
            everyone: () -> Audience = { Bukkit.getServer() },
            onPlayerThread: (Player, () -> Unit) -> Unit,
        ): SlateMessages {
            val loader = { language: String ->
                Messages.load(dataFolder, FOLDER, { bundled() }, logger, language, false)
                    .withBracedNamesIgnoringCase()
                    .withChatPrefix { config().broadcastPrefix }
            }
            return SlateMessages(
                loader(config().language),
                text.withBracedNamesIgnoringCase(),
                config,
                onPlayerThread,
                loader,
                everyone,
            )
        }

        /**
         * The values as MiniMessage tags named in lower case: a [Component] as it is, an [OwnerText] as what
         * [ownerText] renders it to, a style as a tag that applies it, and any other value as plain text, `null` as
         * empty text.
         */
        fun resolvers(values: Map<String, Any?>, ownerText: (String) -> Component): Array<TagResolver> =
            values.map { (name, value) ->
                val tag = name.lowercase(Locale.ROOT)
                when (value) {
                    is Component -> Placeholder.component(tag, value)
                    is OwnerText -> Placeholder.component(tag, ownerText(value.miniMessage))
                    is StyleBuilderApplicable -> Placeholder.styling(tag, value)
                    else -> Placeholder.unparsed(tag, value?.toString().orEmpty())
                }
            }.toTypedArray()

        private fun linesOf(template: String): List<String> =
            if (template.isEmpty()) emptyList() else template.split('\n')
    }
}
