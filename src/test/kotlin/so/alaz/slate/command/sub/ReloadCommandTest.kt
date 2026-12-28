package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bukkit.command.CommandSender
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.DatabaseType
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.taffy.platform.FakeDispatcher

/** `/slate reload` and `/slate debug toggle` run as commands over a [ConfigManager] that reads a real `config.yml`. */
class ReloadCommandTest {
    @TempDir
    lateinit var dataFolder: Path

    private val messages = mockk<SlateMessages>(relaxed = true)
    private val plugin = mockk<SlatePlugin>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + Dispatchers.IO)
    private lateinit var configManager: ConfigManager

    @BeforeEach
    fun setUp() {
        writeConfig()
        configManager = ConfigManager(configPlugin())
        assertTrue(configManager.load().isValid)
        every { sender.hasPermission(any<String>()) } returns true
        every { plugin.globalDispatcher } returns GlobalDispatcher(FakeDispatcher())
        every { plugin.configManager } returns configManager
        val crateManager = mockk<CrateManager> {
            every { reload() } returns ReloadSummary(0, 0, 0, 0, 0, 0, 0, emptyMap(), emptyMap())
        }
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.pluginScope() } returns scope
        every { SlateAPI.configManager() } returns configManager
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.displayService() } returns null
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        unmockkAll()
    }

    @Test
    fun `a reload of a config yml with an error keeps the settings in effect and sends the sender the failure line`() {
        writeConfig("max-bulk-open-amount: 10" to "max-bulk-open-amount: 0")

        reload()

        val line = "The reload failed, so the settings in effect stay active and no value read by this reload is used: " +
            "config.yml has an error: max-bulk-open-amount must be >= 1"
        verify { messages.send(sender, MessageKeys.RELOAD_CONFIG_FAILED, mapOf("line" to line)) }
        assertEquals(10, configManager.current.maxBulkOpenAmount)
        verify(exactly = 0) { messages.send(sender, MessageKeys.RELOAD_RESTART_PENDING, any()) }
    }

    @Test
    fun `a reload after database type changed tells the sender the change waits for a restart`() {
        writeConfig("type: sqlite" to "type: mariadb")

        reload()

        verify { messages.send(sender, MessageKeys.RELOAD_RESTART_PENDING, mapOf("keys" to "database.type")) }
        verify(exactly = 0) { messages.send(sender, MessageKeys.RELOAD_CONFIG_FAILED, any()) }
        assertEquals(DatabaseType.SQLITE, configManager.startup.database.type)
    }

    @Test
    fun `a reload of an unchanged config yml sends neither a failure nor a restart line`() {
        reload()

        verify(exactly = 0) { messages.send(sender, MessageKeys.RELOAD_CONFIG_FAILED, any()) }
        verify(exactly = 0) { messages.send(sender, MessageKeys.RELOAD_RESTART_PENDING, any()) }
    }

    @Test
    fun `debug mode turned on with slate debug toggle stays on through slate reload`() {
        assertEquals(1, execute("slate debug toggle"))
        verify { messages.send(sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "Debug is now true")) }

        reload()

        assertTrue(configManager.debug.isOn)
        assertEquals(1, execute("slate debug toggle"))
        verify { messages.send(sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "Debug is now false")) }
        assertFalse(configManager.debug.isOn)
    }

    /** Runs `/slate reload` and waits until the coroutine it launched has sent its last message. */
    private fun reload() {
        assertEquals(1, execute("slate reload"))
        runBlocking { job.children.toList().forEach { it.join() } }
        verify { messages.send(sender, MessageKeys.RELOAD_COMPLETE, any()) }
    }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    /** Writes the shipped `config.yml` with each pair of [replacements] replaced, failing when one is not found. */
    private fun writeConfig(vararg replacements: Pair<String, String>) {
        var text = checkNotNull(javaClass.classLoader.getResourceAsStream("config.yml")) { "Missing config.yml" }
            .use { String(it.readBytes(), Charsets.UTF_8) }
        for ((from, to) in replacements) {
            assertTrue(text.contains(from), from)
            text = text.replaceFirst(from, to)
        }
        Files.writeString(dataFolder.resolve("config.yml"), text)
    }

    private fun configPlugin(): JavaPlugin {
        val config = mockk<JavaPlugin>()
        every { config.dataFolder } returns dataFolder.toFile()
        every { config.logger } returns Logger.getAnonymousLogger()
        every { config.getResource("config.yml") } answers { javaClass.classLoader.getResourceAsStream("config.yml") }
        return config
    }
}
