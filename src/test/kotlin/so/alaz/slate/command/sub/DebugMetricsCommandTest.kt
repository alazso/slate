package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.util.logging.Logger
import org.bukkit.command.CommandSender
import org.bukkit.plugin.Plugin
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
import so.alaz.slate.metrics.SlateMetrics
import so.alaz.slate.metrics.StartedMetrics
import so.alaz.taffy.platform.ErrorReports

class DebugMetricsCommandTest {
    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `debug metrics needs the debug integrations permission`() {
        val metrics = DebugCommand.node().getChild("metrics")

        assertNotNull(metrics)
        assertTrue(metrics.requirement.test(sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)))
        assertFalse(metrics.requirement.test(sourceWith()))
    }

    @Test
    fun `debug metrics sends a header, the switch and each line of the metrics diagnostics`() {
        val owner = mockk<Plugin> { every { logger } returns Logger.getAnonymousLogger() }
        val started = StartedMetrics(false, SlateMetrics.builder(owner, ErrorReports(), false).start())
        val plugin = mockk<SlatePlugin>()
        every { plugin.metrics } returns started
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.messages() } returns messages
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(1, dispatcher.execute("slate debug metrics", source))

        val sender = source.sender
        verifyOrder {
            messages.send(sender, MessageKeys.DEBUG_METRICS_HEADER, emptyMap())
            messages.send(sender, MessageKeys.DEBUG_METRICS_LINE, mapOf("label" to "metrics.enabled", "value" to "false"))
            messages.send(sender, MessageKeys.DEBUG_METRICS_LINE, mapOf("label" to "bStats", "value" to "not running"))
            messages.send(sender, MessageKeys.DEBUG_METRICS_LINE, mapOf("label" to "FastStats", "value" to "not running"))
            messages.send(
                sender,
                MessageKeys.DEBUG_METRICS_LINE,
                mapOf("label" to "FastStats error tracking", "value" to "off"),
            )
        }
        verify(exactly = 4) { messages.send(sender, MessageKeys.DEBUG_METRICS_LINE, any()) }
    }

    @Test
    fun `debug metrics before Slate has enabled says so`() {
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns null
        every { SlateAPI.messages() } returns messages
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(0, dispatcher.execute("slate debug metrics", source))

        val sender = source.sender
        verify { messages.send(sender, MessageKeys.COMMON_NOT_INITIALIZED, emptyMap()) }
        verify(exactly = 0) { messages.send(any(), MessageKeys.DEBUG_METRICS_HEADER, any()) }
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }
}
