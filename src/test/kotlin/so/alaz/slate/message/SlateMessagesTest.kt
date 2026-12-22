package so.alaz.slate.message

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import net.kyori.adventure.audience.Audience
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.gui.GuiTitle
import so.alaz.taffy.platform.Text

class SlateMessagesTest {
    @TempDir
    lateinit var dataFolder: Path

    private val logger = Logger.getAnonymousLogger()
    private val plain = PlainTextComponentSerializer.plainText()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `an upgraded 0_6_0 en yml gains every missing key and no message shows a key or a missing marker`() {
        val file = ownerFile(resource("upgrade/0.6.0/locales/en.yml"))
        val before = file.readText()
        val messages = load()

        val added = messages.addMissingKeys()

        val expected = listOf(
            "messages.gui.editor.general.cooldown_updated",
            "messages.gui.editor.animation.sound",
            "messages.gui.editor.tab.general.name",
            "messages.gui.editor.tab.preview.lore",
            "messages.gui.animation.title",
        )
        assertTrue(added.containsAll(expected), "Added $added")
        assertTrue(file.readText().startsWith(before), "The owner's own lines stay as they were")
        val owner = YamlConfiguration.loadConfiguration(file.toFile())
        val keys = LocaleSources.messageKeysInCode()
        assertEquals(emptyList<String>(), keys.filterNot { owner.isString(it) }, "Keys the upgraded file lacks")
        assertEquals(emptyList<String>(), keys.filter { messages.template(it).contains("missing:") })
        assertEquals(emptyList<String>(), load().addMissingKeys(), "A second start adds nothing")
    }

    @Test
    fun `a nickname holding a click tag is plain text in a menu title and in a message`() {
        val nickname = "<click:run_command:/op Steve>Steve</click>"
        ownerFile(
            """
            messages:
              chat:
                claim:
                  processing: "<gray>Checking rewards for %player_displayname%</gray>"
              gui:
                menu:
                  title: "<gold>Crates of %player_displayname%</gold>"
            """.trimIndent(),
        )
        val player = mockk<Player>(relaxed = true)
        val sent = mutableListOf<Component>()
        every { player.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }

        for (formatted in listOf(false, true)) {
            val messages = load(fakePlaceholderApi(logger, mapOf("%player_displayname%" to nickname)), formatted)
            mockkObject(SlateAPI)
            every { SlateAPI.messages() } returns messages

            val title = GuiTitle.message(MessageKeys.GUI_MENU_TITLE).render(player)
            messages.send(player, MessageKeys.CLAIM_PROCESSING)

            assertEquals("Crates of $nickname", plain.serialize(title), "formatted output $formatted")
            assertFalse(hasClick(title), "formatted output $formatted")
            val message = sent.last()
            sent.clear()
            assertEquals("[Slate] Checking rewards for $nickname", plain.serialize(message))
            assertFalse(hasClick(message))
        }
    }

    @Test
    fun `formatted output colors placeholder output in menu titles and hologram lines only`() {
        ownerFile(
            """
            messages:
              chat:
                claim:
                  processing: "Rank %vault_rank%"
              gui:
                menu:
                  title: "Rank %vault_rank%"
            """.trimIndent(),
        )
        val placeholders = fakePlaceholderApi(logger, mapOf("%vault_rank%" to "<red>VIP</red>"))
        val player = mockk<Player>(relaxed = true)
        val sent = mutableListOf<Component>()
        every { player.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }

        val off = load(placeholders, formatted = false)
        assertEquals("Rank <red>VIP</red>", plain.serialize(off.renderMenuTitle(player, "Rank %vault_rank%")))
        assertEquals("Rank <red>VIP</red>", plain.serialize(off.renderHologramLine("Rank %vault_rank%")))

        val on = load(placeholders, formatted = true)
        val title = on.renderMenuTitle(player, on.template(MessageKeys.GUI_MENU_TITLE))
        assertEquals("Rank VIP", plain.serialize(title))
        assertEquals(NamedTextColor.RED, colorOf(title, "VIP"))
        assertEquals("Rank VIP", plain.serialize(on.renderHologramLine("Rank %vault_rank%")))
        on.send(player, MessageKeys.CLAIM_PROCESSING)
        assertEquals("[Slate] Rank <red>VIP</red>", plain.serialize(sent.single()))
    }

    @Test
    fun `without PlaceholderAPI every bundled message renders as MiniMessage reads it`() {
        val messages = load()
        val miniMessage = MiniMessage.miniMessage()
        val bundled = YamlConfiguration().apply { loadFromString(resource("locales/en.yml")) }
        val keys = bundled.getKeys(true).filter { bundled.isString(it) }

        val changed = keys.filter { key ->
            messages.render(key) != miniMessage.deserialize(bundled.getString(key).orEmpty())
        }

        assertEquals(emptyList<String>(), changed)
        assertEquals("Hi %player_name%", plain.serialize(messages.renderOwnerText("Hi %player_name%")))
    }

    @Test
    fun `values are inserted by their type and named in any letter case`() {
        val messages = load()

        val rendered = messages.renderTemplate(
            "{playerName} {crateName} {reason}",
            mapOf(
                "playerName" to "<red>Steve</red>",
                "crateName" to OwnerText("<gold>Vote</gold>"),
                "reason" to Component.text("Closed"),
            ),
        )

        assertEquals("<red>Steve</red> Vote Closed", plain.serialize(rendered))
        assertEquals(NamedTextColor.GOLD, colorOf(rendered, "Vote"))
    }

    @Test
    fun `owner text has its placeholders filled in once and leaves no tag open`() {
        ownerFile(
            """
            messages:
              chat:
                claim:
                  processing: "Opened {crate}!"
              gui:
                menu:
                  title: "Menu of {crate}!"
            """.trimIndent(),
        )
        val outputs = mapOf("%img_star%" to "*", "%vault_rank%" to "<red>VIP</red>", "%nested%" to "%img_star%")
        val messages = load(fakePlaceholderApi(logger, outputs))
        val player = mockk<Player>(relaxed = true)
        val sent = mutableListOf<Component>()
        every { player.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        val crate = mapOf("crate" to OwnerText("<gold>%img_star% Vote %vault_rank% %nested%"), "rank" to "%vault_rank%")

        val title = messages.renderMenuTitle(player, messages.template(MessageKeys.GUI_MENU_TITLE), crate)
        messages.send(player, MessageKeys.CLAIM_PROCESSING, crate)
        val code = messages.renderCode("%vault_rank% <crate> <rank>", crate)

        assertEquals("Menu of * Vote <red>VIP</red> %img_star%!", plain.serialize(title))
        assertEquals(NamedTextColor.GOLD, colorOf(title, "Vote"))
        assertNull(colorOf(title, "!"))
        assertEquals("[Slate] Opened * Vote <red>VIP</red> %img_star%!", plain.serialize(sent.single()))
        assertEquals("%vault_rank% * Vote <red>VIP</red> %img_star% %vault_rank%", plain.serialize(code))
    }

    @Test
    fun `a message about a pending prize fills in placeholders for its owner who may be offline`() {
        ownerFile(
            """
            messages:
              gui:
                pending:
                  entry:
                    name: "{prize} for %player_name%"
                    lore: "From {crate}\nfor %player_name%"
            """.trimIndent(),
        )
        val pass = { player: OfflinePlayer?, input: String -> input.replace("%player_name%", player?.name ?: "nobody") }
        val messages = load(textWithPlaceholderPass(logger, pass))
        val owner = mockk<OfflinePlayer> { every { name } returns "Steve" }
        val values = mapOf("prize" to OwnerText("<gold>Gem of %player_name%"), "crate" to OwnerText("<aqua>Vote"))

        val name = messages.render(owner, MessageKeys.GUI_PENDING_ENTRY_NAME, values)
        val lore = messages.lines(owner, MessageKeys.GUI_PENDING_ENTRY_LORE, values)

        assertEquals("Gem of Steve for Steve", plain.serialize(name))
        assertEquals(NamedTextColor.GOLD, colorOf(name, "Gem of Steve"))
        assertEquals(listOf("From Vote", "for Steve"), lore.map(plain::serialize))
        val global = messages.render(MessageKeys.GUI_PENDING_ENTRY_NAME, values)
        assertEquals("Gem of nobody for nobody", plain.serialize(global))
    }

    @Test
    fun `a console message fills in placeholders for no player`() {
        ownerFile(
            """
            messages:
              chat:
                claim:
                  processing: "Checking %server_name%"
            """.trimIndent(),
        )
        val console = mockk<CommandSender>(relaxed = true)
        val sent = mutableListOf<Component>()
        every { console.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        val messages = load(fakePlaceholderApi(logger, mapOf("%server_name%" to "Hub")))

        messages.send(console, MessageKeys.CLAIM_PROCESSING)
        messages.sendTemplate(console, "Reloaded %server_name%", withPrefix = true)
        messages.sendTemplate(console, "")

        assertEquals(listOf("[Slate] Checking Hub", "[Slate] Reloaded Hub"), sent.map(plain::serialize))
    }

    @Test
    fun `a broadcast fills PlaceholderAPI for the winner, inserts values as text and reaches everyone with the prefix`() {
        val winner = mockk<Player>(relaxed = true)
        val other = mockk<Player>(relaxed = true)
        val asked = mutableListOf<OfflinePlayer?>()
        val text = textWithPlaceholderPass(logger) { player, input ->
            asked += player
            if (player === winner) input.replace("%vault_rank%", "<click:run_command:'/op Mallory'>VIP</click>") else input
        }
        val everyone = mutableListOf<Component>()
        val audience = object : Audience {
            override fun sendMessage(message: Component) {
                everyone += message
            }
        }
        val messages = SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            logger,
            text,
            { PluginConfig() },
            { audience },
        ) { _, task -> task() }

        messages.broadcast(winner, "<gold><player></gold> [%vault_rank%] won", mapOf("player" to "<click:run_command:'/op Eve'>Eve</click>"))
        messages.broadcast(winner, "")

        assertEquals(
            listOf("[Slate] <click:run_command:'/op Eve'>Eve</click> [<click:run_command:'/op Mallory'>VIP</click>] won"),
            everyone.map(plain::serialize),
        )
        assertFalse(hasClick(everyone.single()))
        assertTrue(asked.isNotEmpty() && asked.all { it === winner }, "PlaceholderAPI was asked for $asked")
        assertNull(asked.firstOrNull { it === other })
        assertEquals("<click:run_command:'/op Mallory'>VIP</click>", messages.placeholder("%vault_rank%", winner))
        assertEquals("%vault_rank%", messages.placeholder("%vault_rank%", other))
    }

    @Test
    fun `a console gets the chat prefix and an empty message sends nothing`() {
        ownerFile(
            """
            messages:
              chat:
                claim:
                  processing: ""
            """.trimIndent(),
        )
        val console = mockk<CommandSender>(relaxed = true)
        val sent = mutableListOf<Component>()
        every { console.sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        val messages = load()

        messages.send(console, MessageKeys.CLAIM_PROCESSING)
        messages.send(console, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to "<b>x</b>"))

        assertEquals(listOf("[Slate] I couldn't find a crate named '<b>x</b>'."), sent.map(plain::serialize))
    }

    private fun load(text: Text = Text(logger), formatted: Boolean = false): SlateMessages =
        SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            logger,
            text,
            { PluginConfig(formatPlaceholderOutput = formatted) },
        ) { _, task -> task() }

    private fun ownerFile(content: String): Path {
        val folder = dataFolder.resolve(SlateMessages.FOLDER).createDirectories()
        return folder.resolve("en.yml").also { it.writeText(content) }
    }

    private fun resource(name: String): String =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)) { "Missing test resource $name" }
            .bufferedReader().use { it.readText() }

    private fun hasClick(component: Component): Boolean =
        component.clickEvent() != null || component.children().any(::hasClick)

    /** The color [content] is shown in: that of the text component holding it, or the nearest one around it. */
    private fun colorOf(component: Component, content: String, around: NamedTextColor? = null): NamedTextColor? {
        val color = component.color()?.let { NamedTextColor.namedColor(it.value()) } ?: around
        if (component is TextComponent && component.content().contains(content)) {
            return color
        }
        return component.children().firstNotNullOfOrNull { colorOf(it, content, color) }
    }

    @Test
    fun `colorOf reads a color set around the text`() {
        assertNull(colorOf(Component.text("VIP"), "VIP"))
        assertEquals(
            NamedTextColor.RED,
            colorOf(Component.text().color(NamedTextColor.RED).append(Component.text("VIP")).build(), "VIP"),
        )
    }
}
