package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import io.papermc.paper.command.brigadier.CommandSourceStack
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.storage.TaffyStorage
import so.alaz.taffy.platform.DiagnosticReport

class DebugStorageCommandTest {
    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `debug storage needs the debug database permission`() {
        val storage = DebugCommand.node().getChild("storage")

        assertNotNull(storage)
        assertTrue(storage.requirement.test(sourceWith(SlatePermissions.ADMIN_DEBUG_DATABASE)))
        assertFalse(storage.requirement.test(sourceWith()))
    }

    @Test
    fun `debug storage sends a header and each diagnostics line as its label and value`() {
        val storage = mockk<TaffyStorage>()
        every { storage.diagnostics() } returns listOf(
            DiagnosticReport.Line("Database", "PostgreSQL"),
            DiagnosticReport.Line("State", "open"),
            DiagnosticReport.Line("Pool", "1 active, 9 idle, 0 waiting, 10 max"),
            DiagnosticReport.Line("Driver", "PostgreSQL JDBC Driver 42.7.5"),
        )
        val plugin = mockk<SlatePlugin>()
        every { plugin.storageService } returns storage
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.messages() } returns messages
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_DATABASE)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(1, dispatcher.execute("slate debug storage", source))

        val sender = source.sender
        verifyOrder {
            messages.send(sender, MessageKeys.DEBUG_STORAGE_HEADER, emptyMap())
            messages.send(sender, MessageKeys.DEBUG_STORAGE_LINE, mapOf("label" to "Database", "value" to "PostgreSQL"))
            messages.send(sender, MessageKeys.DEBUG_STORAGE_LINE, mapOf("label" to "State", "value" to "open"))
            messages.send(
                sender,
                MessageKeys.DEBUG_STORAGE_LINE,
                mapOf("label" to "Pool", "value" to "1 active, 9 idle, 0 waiting, 10 max"),
            )
            messages.send(
                sender,
                MessageKeys.DEBUG_STORAGE_LINE,
                mapOf("label" to "Driver", "value" to "PostgreSQL JDBC Driver 42.7.5"),
            )
        }
        verify(exactly = 4) { messages.send(sender, MessageKeys.DEBUG_STORAGE_LINE, any()) }
    }

    @Test
    fun `debug storage before Slate has enabled says so`() {
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns null
        every { SlateAPI.messages() } returns messages
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_DATABASE)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(0, dispatcher.execute("slate debug storage", source))

        val sender = source.sender
        verify { messages.send(sender, MessageKeys.COMMON_NOT_INITIALIZED, emptyMap()) }
        verify(exactly = 0) { messages.send(any(), MessageKeys.DEBUG_STORAGE_HEADER, any()) }
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }
}
