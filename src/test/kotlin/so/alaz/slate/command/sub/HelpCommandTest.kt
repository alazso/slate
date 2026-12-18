package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.ArgumentCommandNode
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.LiteralCommandNode
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import net.kyori.adventure.text.Component
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class HelpCommandTest {
    private val root = SlateCommands.adminRoot()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `every subcommand of the slate tree is listed with the slate prefix`() {
        val entries = HelpCommand.entries(root, sourceWith(all = true))

        val subcommands = literalPaths(root).filter { runsACommand(it.last()) }.map { path -> path.map { it.literal } }
        val missing = subcommands.filterNot { path ->
            entries.any { it.path.take(path.size) == path && it.usage.startsWith("/slate ${path.joinToString(" ")}") }
        }
        assertEquals(emptyList<List<String>>(), missing, "Subcommands /slate help leaves out")
        assertTrue(entries.all { it.usage.startsWith("/slate ") }, "Usages: ${entries.map { it.usage }}")
        listOf(
            "editor", "crate create", "crate clone", "crate rename", "crate get", "crate set", "crate unset",
            "audit", "backup", "restore", "pity get", "pity reset", "anchor tp", "anchor refresh", "debug toggle",
        ).forEach { path ->
            assertTrue(entries.any { it.path == path.split(' ') }, "/slate $path is listed")
        }
    }

    @Test
    fun `a usage shows the arguments and the optional rest of its command`() {
        val usages = HelpCommand.entries(root, sourceWith(all = true)).map { it.usage }

        assertTrue("/slate help [<page>]" in usages, "Usages: $usages")
        assertTrue("/slate key give <player> <crate> <amount> [<flags>]" in usages, "Usages: $usages")
        assertTrue("/slate key clear <player> [<crate> [<flags>]|<flags>]" in usages, "Usages: $usages")
        assertTrue("/slate crate editor [<crate>]" in usages, "Usages: $usages")
        assertTrue(
            "/slate crate addreward <crate> hand <reward> [tier <tierValue> [value <number>]|value <number>]" in usages,
            "Usages: $usages",
        )
        assertTrue("/slate crate addreward <crate> item <reward> <item>" in usages, "Usages: $usages")
        assertEquals(usages.distinct(), usages, "No usage is listed twice")
    }

    @Test
    fun `only the commands whose requirements pass for the sender are listed`() {
        val entries = HelpCommand.entries(
            root,
            sourceWith("slate.admin.help", "slate.admin.key.give", "slate.tier.list"),
        )

        assertEquals(
            listOf(
                "/slate help [<page>]",
                "/slate key give <player> <crate> <amount> [<flags>]",
                "/slate tier list <crate>",
            ),
            entries.map { it.usage },
        )
    }

    @Test
    fun `an aggregate permission lists every command it grants`() {
        val paths = HelpCommand.entries(root, sourceWith("slate.admin.reward")).map { it.path }

        assertEquals(
            listOf(listOf("reward", "weight"), listOf("reward", "chance"), listOf("reward", "tier")),
            paths,
        )
    }

    @Test
    fun `every listed command has a description in the bundled en yml`() {
        val bundled = bundledEnglish()
        val entries = HelpCommand.entries(root, sourceWith(all = true))

        assertEquals(emptyList<String>(), entries.map { it.descriptionKey }.filterNot { bundled.isString(it) })
    }

    @Test
    fun `every subcommand of the slate tree is suggested in tab completion`() {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(root)
        val source = sourceWith(all = true)

        val missing = mutableListOf<String>()
        walkLiterals(root, "slate ") { input, literal ->
            val suggested = dispatcher.getCompletionSuggestions(dispatcher.parse(input, source)).join().list.map { it.text }
            if (literal !in suggested) missing += "$input$literal"
        }

        assertEquals(emptyList<String>(), missing, "Literals tab completion leaves out")
    }

    @Test
    fun `help sends a header and one line per command with its description`() {
        val messages = mockk<SlateMessages>(relaxed = true)
        val description = Component.text("Reload everything")
        every { messages.has(any()) } returns true
        every { messages.render(any<String>(), any()) } returns description
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        val sender = mockk<CommandSender>(relaxed = true)
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(root)
        val total = HelpCommand.entries(root, source).size

        assertEquals(1, dispatcher.execute("slate help", source))

        val pages = (total - 1) / 8 + 1
        verify { messages.send(sender, MessageKeys.HELP_HEADER, mapOf("page" to 1, "totalPages" to pages)) }
        verify {
            messages.send(
                sender,
                MessageKeys.HELP_LINE,
                mapOf("command" to "/slate reload", "description" to description),
            )
        }
        verify { messages.render(MessageKeys.HELP_COMMAND_PREFIX + "reload", emptyMap()) }
        verify(exactly = 8) { messages.send(sender, MessageKeys.HELP_LINE, any()) }
        verify { messages.send(sender, MessageKeys.HELP_FOOTER, mapOf("nextPage" to 2)) }
    }

    @Test
    fun `a description the locale files lack leaves the description empty`() {
        val messages = mockk<SlateMessages>(relaxed = true)
        every { messages.has(any()) } returns false
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        val sender = mockk<CommandSender>(relaxed = true)
        every { sender.hasPermission(any<String>()) } answers { firstArg<String>() == "slate.admin.help" }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(root)

        assertEquals(1, dispatcher.execute("slate help 3", source))

        verify { messages.send(sender, MessageKeys.HELP_PAGE_INVALID, mapOf("page" to 3, "resolvedPage" to 1)) }
        verify {
            messages.send(
                sender,
                MessageKeys.HELP_LINE,
                mapOf("command" to "/slate help [<page>]", "description" to Component.empty()),
            )
        }
        verify(exactly = 0) { messages.render(any<String>(), any()) }
    }

    /** Each path of literal nodes from below [node] that runs through literal nodes alone. */
    private fun literalPaths(node: CommandNode<CommandSourceStack>): List<List<LiteralCommandNode<CommandSourceStack>>> =
        node.children.filterIsInstance<LiteralCommandNode<CommandSourceStack>>().flatMap { child ->
            listOf(listOf(child)) + literalPaths(child).map { listOf(child) + it }
        }

    private fun runsACommand(node: CommandNode<CommandSourceStack>): Boolean =
        node.command != null || node.children.any { runsACommand(it) }

    /** Calls [check] with the input that ends before each literal node below [node], and the literal. */
    private fun walkLiterals(node: CommandNode<CommandSourceStack>, input: String, check: (String, String) -> Unit) {
        node.children.forEach { child ->
            when (child) {
                is LiteralCommandNode -> {
                    check(input, child.literal)
                    walkLiterals(child, "$input${child.literal} ", check)
                }
                is ArgumentCommandNode<CommandSourceStack, *> -> {
                    val value = when (child.type) {
                        is IntegerArgumentType, is DoubleArgumentType -> "1"
                        else -> "x"
                    }
                    walkLiterals(child, "$input$value ", check)
                }
            }
        }
    }

    private fun sourceWith(vararg permissions: String, all: Boolean = false): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { all || permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }

    private fun bundledEnglish(): YamlConfiguration {
        val stream = checkNotNull(javaClass.classLoader.getResourceAsStream("locales/en.yml")) {
            "Missing locales/en.yml resource"
        }
        return YamlConfiguration().apply { loadFromString(stream.bufferedReader().use { it.readText() }) }
    }
}
