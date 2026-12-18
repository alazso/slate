package so.alaz.slate.gui.editor

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.command.SlateCommands
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class EditorCommandsTest {
    private val id = UUID.randomUUID()
    private val player = mockk<Player>(relaxed = true).also { every { it.uniqueId } returns id }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `simulate and chances name commands the slate command tree parses to the end`() {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())
        val sender = mockk<Player>(relaxed = true)
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>(relaxed = true)
        every { source.sender } returns sender

        for (command in listOf(EditorCommands.simulate("astral", 1000), EditorCommands.chances("astral"))) {
            val parsed = dispatcher.parse(command, source)

            assertTrue(parsed.exceptions.isEmpty(), "$command failed with ${parsed.exceptions}")
            assertFalse(parsed.reader.canRead(), "$command left ${parsed.reader.remaining} unparsed")
            assertTrue(parsed.context.command != null, "$command names no executable node")
        }
    }

    @Test
    fun `a command runs as the player on the player's thread`() = runTest {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        every { player.performCommand(any()) } returns true
        val dispatcher = FakeDispatcher()

        assertTrue(EditorCommands.perform(dispatcher, player, EditorCommands.chances("astral")))

        verify(exactly = 1) { player.performCommand("slate crate chances astral") }
        assertEquals(listOf(ThreadTag.entity(id)), dispatcher.tags())
    }

    @Test
    fun `a command the player's thread refuses does not run`() = runTest {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()

        assertFalse(EditorCommands.perform(dispatcher, player, EditorCommands.simulate("astral", 10)))

        verify(exactly = 0) { player.performCommand(any()) }
    }
}
