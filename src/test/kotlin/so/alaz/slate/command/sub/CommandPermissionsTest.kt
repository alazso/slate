package so.alaz.slate.command.sub

import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommandPermissionsTest {
    @Test
    fun `open command requires open permission`() {
        val source = sourceWith("slate.player.open")
        assertTrue(OpenCommand.node().requirement.test(source))
        assertFalse(OpenCommand.node().requirement.test(sourceWith()))
    }

    @Test
    fun `preview command requires preview permission`() {
        val source = sourceWith("slate.player.preview")
        assertTrue(PreviewCommand.node().requirement.test(source))
        assertFalse(PreviewCommand.node().requirement.test(sourceWith()))
    }

    @Test
    fun `list command requires list permission`() {
        val source = sourceWith("slate.player.list")
        assertTrue(ListCommand.node().requirement.test(source))
        assertFalse(ListCommand.node().requirement.test(sourceWith()))
    }

    @Test
    fun `reload command requires reload permission`() {
        val source = sourceWith("slate.admin.reload")
        assertTrue(ReloadCommand.node().requirement.test(source))
        assertFalse(ReloadCommand.node().requirement.test(sourceWith()))
    }

    @Test
    fun `key subcommands require singular admin key permissions`() {
        val root = KeyCommand.node()
        assertTrue(root.getChild("give").requirement.test(sourceWith("slate.admin.key.give")))
        assertFalse(root.getChild("give").requirement.test(sourceWith()))

        assertTrue(root.getChild("take").requirement.test(sourceWith("slate.admin.key.take")))
        assertFalse(root.getChild("take").requirement.test(sourceWith()))

        assertTrue(root.getChild("set").requirement.test(sourceWith("slate.admin.key.set")))
        assertFalse(root.getChild("set").requirement.test(sourceWith()))
    }

    @Test
    fun `debug quick-hit commands require granular debug permissions`() {
        val root = DebugCommand.node()
        val crate = root.getChild("crate")
        val player = root.getChild("player")
        val eligibility = root.getChild("eligibility")
        assertNotNull(crate)
        assertNotNull(player)
        assertNotNull(eligibility)

        assertTrue(crate.requirement.test(sourceWith("slate.admin.debug.crate")))
        assertFalse(crate.requirement.test(sourceWith()))
        assertTrue(player.requirement.test(sourceWith("slate.admin.debug.player")))
        assertFalse(player.requirement.test(sourceWith()))
        assertTrue(eligibility.requirement.test(sourceWith("slate.admin.debug.eligibility")))
        assertFalse(eligibility.requirement.test(sourceWith()))
        assertNotNull(crate.getChild("crate"))
        assertNotNull(eligibility.getChild("crate"))
    }

    @Test
    fun `anchor quick-hit commands require granular anchor permissions`() {
        val root = AnchorCommand.node()
        val teleport = root.getChild("tp")
        val refresh = root.getChild("refresh")
        assertNotNull(teleport)
        assertNotNull(refresh)

        assertTrue(teleport.requirement.test(sourceWith("slate.admin.anchor.tp")))
        assertFalse(teleport.requirement.test(sourceWith()))
        assertTrue(refresh.requirement.test(sourceWith("slate.admin.anchor.refresh")))
        assertFalse(refresh.requirement.test(sourceWith()))
        assertNotNull(teleport.getChild("crate"))
    }

    @Test
    fun `crate edit commands require crate edit permissions`() {
        val root = CrateProbabilityCommand.node()
        val create = root.getChild("create")
        val set = root.getChild("set")
        val addReward = root.getChild("addreward")
        val editor = root.getChild("editor")
        assertNotNull(create)
        assertNotNull(set)
        assertNotNull(addReward)
        assertNotNull(editor)

        assertTrue(create.requirement.test(sourceWith("slate.crate.create")))
        assertFalse(create.requirement.test(sourceWith()))
        assertTrue(set.requirement.test(sourceWith("slate.crate.set")))
        assertFalse(set.requirement.test(sourceWith()))
        assertTrue(addReward.requirement.test(sourceWith("slate.crate.addreward")))
        assertFalse(addReward.requirement.test(sourceWith()))
        assertTrue(editor.requirement.test(sourceWith("slate.crate.editor")))
        assertFalse(editor.requirement.test(sourceWith()))
        assertNotNull(editor.getChild("crate"))
    }

    @Test
    fun `an aggregate permission passes every node of its namespace`() {
        val crate = CrateProbabilityCommand.node()
        assertTrue(crate.requirement.test(sourceWith("slate.admin.crate")))
        assertTrue(crate.getChild("delete").requirement.test(sourceWith("slate.admin.probability")))
        assertFalse(crate.getChild("delete").requirement.test(sourceWith("slate.crate.create")))

        val tier = TierProbabilityCommand.node()
        assertTrue(tier.getChild("rename").requirement.test(sourceWith("slate.admin.probability")))
        assertFalse(tier.getChild("rename").requirement.test(sourceWith("slate.admin.reward")))
    }

    @Test
    fun `no command file calls hasPermission inside a requires block`() {
        val folder = Path.of("src", "main", "kotlin", "so", "alaz", "slate", "command")
        val files = Files.walk(folder).use { paths -> paths.filter { it.isRegularFile() && it.extension == "kt" }.toList() }

        val offenders = files.flatMap { file ->
            val text = file.readText()
            REQUIRES.findAll(text)
                .map { argumentOf(text, it.range.last + 1) }
                .filter { "hasPermission" in it }
                .map { "${file.fileName}: requires$it" }
                .toList()
        }

        assertTrue(files.size > 20, "Found only ${files.size} command files under $folder")
        assertEquals(emptyList<String>(), offenders)
    }

    /** The bracketed text that opens at the first `(` or `{` from [from] in [text], up to its closing bracket. */
    private fun argumentOf(text: String, from: Int): String {
        val open = (from until text.length).first { text[it] == '(' || text[it] == '{' }
        var depth = 0
        for (index in open until text.length) {
            when (text[index]) {
                '(', '{' -> depth++
                ')', '}' -> if (--depth == 0) return text.substring(open, index + 1)
            }
        }
        return text.substring(open)
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }

    private companion object {
        val REQUIRES = Regex("""\.requires\b""")
    }
}
