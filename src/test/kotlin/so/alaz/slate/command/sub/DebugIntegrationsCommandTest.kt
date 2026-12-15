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
import so.alaz.slate.integration.IntegrationStatuses
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus

class DebugIntegrationsCommandTest {
    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `debug integrations needs the debug integrations permission`() {
        val integrations = DebugCommand.node().getChild("integrations")

        assertNotNull(integrations)
        assertTrue(integrations.requirement.test(sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)))
        assertFalse(integrations.requirement.test(sourceWith()))
    }

    @Test
    fun `debug integrations sends the summary then one line per integration in order`() {
        val statuses = IntegrationStatuses(
            economy = {
                HookStatus(
                    "Vault",
                    HookState.NOT_REGISTERED,
                    "1.7.3",
                    "Vault is installed, but no economy plugin has registered with it. Install one, such as EssentialsX.",
                )
            },
            regions = { HookStatus("WorldGuard", HookState.ON, "7.0.14", null) },
            placeholders = { HookStatus("PlaceholderAPI", HookState.NOT_INSTALLED, null, null) },
            customItems = {
                listOf(
                    HookStatus("Nexo", HookState.ON, "1.8", null),
                    HookStatus("ItemsAdder", HookState.LOADING, "4.0", null),
                )
            },
        )
        val plugin = mockk<SlatePlugin>()
        every { plugin.integrations } returns statuses
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.crateManager() } returns null
        every { SlateAPI.economyService() } returns null
        every { SlateAPI.configManager() } returns null
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(1, dispatcher.execute("slate debug integrations", source))

        val sender = source.sender
        verifyOrder {
            messages.send(
                sender,
                MessageKeys.DEBUG_INTEGRATIONS_SUMMARY,
                mapOf("states" to "probes[crate-manager=unavailable] currency[none default=n/a/n/a]"),
            )
            messages.send(
                sender,
                MessageKeys.DEBUG_INTEGRATIONS_LINE,
                mapOf(
                    "line" to "Vault 1.7.3 has nothing registered with it. Vault is installed, but no economy " +
                        "plugin has registered with it. Install one, such as EssentialsX.",
                ),
            )
            messages.send(sender, MessageKeys.DEBUG_INTEGRATIONS_LINE, mapOf("line" to "WorldGuard on"))
            messages.send(sender, MessageKeys.DEBUG_INTEGRATIONS_LINE, mapOf("line" to "PlaceholderAPI not installed"))
            messages.send(sender, MessageKeys.DEBUG_INTEGRATIONS_LINE, mapOf("line" to "Nexo on"))
            messages.send(
                sender,
                MessageKeys.DEBUG_INTEGRATIONS_LINE,
                mapOf("line" to "ItemsAdder on, waiting for its items to load"),
            )
        }
        verify(exactly = 1) { messages.send(sender, MessageKeys.DEBUG_INTEGRATIONS_SUMMARY, any()) }
        verify(exactly = 5) { messages.send(sender, MessageKeys.DEBUG_INTEGRATIONS_LINE, any()) }
    }

    @Test
    fun `debug integrations before Slate has enabled says so`() {
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns null
        every { SlateAPI.messages() } returns messages
        val source = sourceWith(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())

        assertEquals(0, dispatcher.execute("slate debug integrations", source))

        val sender = source.sender
        verify { messages.send(sender, MessageKeys.COMMON_NOT_INITIALIZED, emptyMap()) }
        verify(exactly = 0) { messages.send(any(), MessageKeys.DEBUG_INTEGRATIONS_SUMMARY, any()) }
        verify(exactly = 0) { messages.send(any(), MessageKeys.DEBUG_INTEGRATIONS_LINE, any()) }
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }
}
