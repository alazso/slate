package so.alaz.slate.gui.editor

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.message.SlateMessages
import so.alaz.taffy.platform.Durations

class GeneralMutationSupportCooldownTest {
    private val tempDir = Files.createTempDirectory("slate-editor-cooldown-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml").toFile()
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val player = mockk<Player>(relaxed = true)

    /** The reasons the refusal of each prompt gave, as plain text; a refused prompt ends without an answer. */
    private val refusals = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a cooldown of 90s set in the editor is written as 90s and loads`() = runTest {
        val manager = editorWithInput("90s")

        assertTrue(GeneralMutationSupport.promptCooldown(clickContext(), "alpha"))

        assertEquals("90s", YamlConfiguration.loadConfiguration(crateFile).getString("cooldown"))
        assertEquals(90.seconds, manager.byId("alpha")?.cooldown)
        verify { messages.sendActionBar(player, "messages.gui.editor.general.cooldown_updated", mapOf("duration" to "90s")) }
    }

    @Test
    fun `a cooldown of 1d set in the editor is written as 1d and loads`() = runTest {
        val manager = editorWithInput("1d")

        assertTrue(GeneralMutationSupport.promptCooldown(clickContext(), "alpha"))

        assertEquals("1d", YamlConfiguration.loadConfiguration(crateFile).getString("cooldown"))
        assertEquals(1.days, manager.byId("alpha")?.cooldown)
    }

    @Test
    fun `the editor prompt names the accepted duration form`() = runTest {
        editorWithInput("90s")

        GeneralMutationSupport.promptCooldown(clickContext(), "alpha")

        coVerify {
            EditorPromptSupport.prompt(
                any(),
                "messages.gui.ask.general.cooldown",
                mapOf("expected" to Durations.EXPECTED),
                "0s",
                any(),
            )
        }
    }

    @Test
    fun `the editor prompt refuses a cooldown Durations rejects with the accepted form and writes nothing`() = runTest {
        val rejected = listOf("-5s", "+5s", "1.5h", "5 m", "90", "1h30m", "")
        rejected.forEach { input ->
            val manager = editorWithInput(input)
            val before = crateFile.readText()

            assertFalse(GeneralMutationSupport.promptCooldown(clickContext(), "alpha"), input)

            assertEquals(listOf("messages.gui.ask.general.cooldown_invalid"), refusals, input)
            verify { EditorPromptSupport.reason("messages.gui.ask.general.cooldown_invalid", mapOf("expected" to Durations.EXPECTED)) }
            assertEquals(before, crateFile.readText(), input)
            assertEquals(Duration.ZERO, manager.byId("alpha")?.cooldown, input)
        }
    }

    @Test
    fun `the editor prompt takes a cooldown Durations reads`() = runTest {
        editorWithInput("90s")

        assertTrue(GeneralMutationSupport.promptCooldown(clickContext(), "alpha"))

        assertEquals(emptyList<String>(), refusals)
    }

    @Test
    fun `the editor reads and writes cooldowns as Durations does`() {
        assertEquals(90.seconds, GeneralMutationSupport.parseCooldown(" 90S "))
        assertEquals(1500.milliseconds, GeneralMutationSupport.parseCooldown("1500ms"))
        assertNull(GeneralMutationSupport.parseCooldown("-90s"))

        assertEquals("90s", GeneralMutationSupport.formatCooldown(90.seconds))
        assertEquals("2h", GeneralMutationSupport.formatCooldown(120.minutes))
        assertEquals("1d", GeneralMutationSupport.formatCooldown(24.hours))
        assertEquals("1500ms", GeneralMutationSupport.formatCooldown(1500.milliseconds))
        assertEquals("0s", GeneralMutationSupport.formatCooldown(Duration.ZERO))
    }

    private fun editorWithInput(input: String): CrateManager {
        crateFile.parentFile.mkdirs()
        crateFile.writeText(crateYaml())
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()

        mockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, tempDir)
        refusals.clear()
        coEvery { EditorPromptSupport.prompt(any(), any(), any(), any(), any()) } answers {
            val reason = arg<(String) -> Component?>(4)(input)
            if (reason == null) {
                input
            } else {
                refusals += PlainTextComponentSerializer.plainText().serialize(reason)
                null
            }
        }
        every { EditorPromptSupport.reason(any(), any()) } answers { Component.text(firstArg<String>()) }
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        return manager
    }

    private fun clickContext() = GuiClickContext(player, mockk(relaxed = true), 30, ClickType.LEFT)

    private fun crateYaml(): String = """
        name: Alpha
        required-keys: 1
        max-pulls: -1
        cooldown: 0s
        allowed-worlds:
          - world
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent()
}
