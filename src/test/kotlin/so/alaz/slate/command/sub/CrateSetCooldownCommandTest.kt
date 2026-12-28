package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.platform.Durations

class CrateSetCooldownCommandTest {
    private val tempDir = Files.createTempDirectory("slate-set-cooldown-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml").toFile()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `set cooldown writes the value as Durations formats it and the crate loads with it`() {
        val manager = crateManager()

        assertEquals(1, execute("crate set alpha cooldown  120S "))

        assertEquals("2m", YamlConfiguration.loadConfiguration(crateFile).getString("cooldown"))
        assertEquals(2.minutes, manager.byId("alpha")?.cooldown)
        verify { messages.send(sender, MessageKeys.CRATE_PATH_SET, mapOf("path" to "cooldown", "crate" to "alpha")) }
    }

    @Test
    fun `set cooldown keeps a value in seconds that is not a whole number of minutes`() {
        val manager = crateManager()

        assertEquals(1, execute("crate set alpha cooldown 90s"))

        assertEquals("90s", YamlConfiguration.loadConfiguration(crateFile).getString("cooldown"))
        assertEquals(90.seconds, manager.byId("alpha")?.cooldown)
    }

    @Test
    fun `set cooldown refuses a value Durations rejects and leaves the crate file unchanged`() {
        val manager = crateManager()
        val before = crateFile.readText()

        assertEquals(0, execute("crate set alpha cooldown 1h30m"))

        assertEquals(before, crateFile.readText())
        assertEquals(Duration.ZERO, manager.byId("alpha")?.cooldown)
        verify { messages.sendTemplate(sender, "<red>Invalid duration: expected ${Durations.EXPECTED}.</red>", any(), false) }
    }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(CrateProbabilityCommand.node())
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    private fun crateManager(): CrateManager {
        crateFile.parentFile.mkdirs()
        crateFile.writeText(
            """
            name: Alpha
            required-keys: 1
            max-pulls: -1
            cooldown: 0s
            key:
              material: TRIPWIRE_HOOK
            prizes:
              p1:
                weight: 1
                items:
                  - DIAMOND
            """.trimIndent(),
        )
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()

        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, tempDir)
        return manager
    }
}
