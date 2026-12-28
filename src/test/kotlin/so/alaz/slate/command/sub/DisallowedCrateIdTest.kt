package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.io.path.name
import kotlinx.coroutines.test.runTest
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.admin.CrateAdminOperations
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.editor.CrateManagerGui
import so.alaz.slate.gui.editor.EditorPromptSupport
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class DisallowedCrateIdTest {
    private val tempDir = Files.createTempDirectory("slate-crate-id-test")
    private val cratesDir = tempDir.resolve("crates").also { Files.createDirectories(it) }
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)
    private val goldYaml = """
        config-version: 2
        name: Gold
        required-keys: 1
        cooldown: 0s
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent()

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `an id that starts with a dot is refused and a dot after its first character is accepted`() {
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId(".gold"))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId("."))
        assertTrue(ProbabilityCommandSupport.isAllowedCrateId("gold"))
        assertTrue(ProbabilityCommandSupport.isAllowedCrateId("gold.v2"))
    }

    @Test
    fun `an id must start with a letter or a digit`() {
        for (id in listOf("-gold", "_gold", "+gold", "--confirm")) {
            assertFalse(ProbabilityCommandSupport.isAllowedCrateId(id), id)
        }
        for (id in listOf("Gold", "9lives", "g", "gold_-.+v2")) {
            assertTrue(ProbabilityCommandSupport.isAllowedCrateId(id), id)
        }
    }

    @Test
    fun `an id may have up to the most characters and no more`() {
        val longest = "g".repeat(ProbabilityCommandSupport.MAX_CRATE_ID_LENGTH)

        assertEquals(64, ProbabilityCommandSupport.MAX_CRATE_ID_LENGTH)
        assertTrue(ProbabilityCommandSupport.isAllowedCrateId(longest))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId(longest + "g"))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId(""))
    }

    @Test
    fun `crate create refuses an id that is too long or starts with a dash and writes no file`() {
        crateManager()
        val tooLong = "g".repeat(ProbabilityCommandSupport.MAX_CRATE_ID_LENGTH + 1)

        assertEquals(0, execute("crate create $tooLong"))
        assertEquals(0, execute("crate create -gold"))

        assertEquals(setOf("gold.yml"), crateFileNames())
        verifyRefused(sender, tooLong)
        verifyRefused(sender, "-gold")
    }

    @Test
    fun `crate create refuses an id that starts with a dot and writes no file`() {
        crateManager()

        assertEquals(0, execute("crate create .gold"))

        assertEquals(setOf("gold.yml"), crateFileNames())
        verifyRefused(sender, ".gold")
    }

    @Test
    fun `crate clone refuses a target id that starts with a dot and copies no file`() {
        val manager = crateManager()

        assertEquals(0, execute("crate clone gold .gold"))

        assertEquals(setOf("gold.yml"), crateFileNames())
        assertNotNull(manager.byId("gold"))
        verifyRefused(sender, ".gold")
    }

    @Test
    fun `crate rename refuses a new id that starts with a dot and leaves the crate file and crate in place`() {
        val manager = crateManager()
        val before = Files.readString(cratesDir.resolve("gold.yml"))

        assertEquals(0, execute("crate rename gold .gold"))

        assertEquals(setOf("gold.yml"), crateFileNames())
        assertEquals(before, Files.readString(cratesDir.resolve("gold.yml")))
        assertNotNull(manager.byId("gold"))
        verifyRefused(sender, ".gold")
    }

    @Test
    fun `crate clone and rename accept an id with a dot after its first character`() {
        val manager = crateManager()

        assertEquals(1, execute("crate clone gold gold.v2"))
        assertEquals(1, execute("crate rename gold.v2 gold.v3"))

        assertEquals(setOf("gold.yml", "gold.v3.yml"), crateFileNames())
        assertNotNull(manager.byId("gold.v3"))
    }

    @Test
    fun `createDefault and clone return DisallowedId for an id that starts with a dot and write no file`() = runTest {
        crateManager()

        assertEquals(CrateAdminOperations.Result.DisallowedId(".gold"), CrateAdminOperations.createDefault(".gold"))
        assertEquals(CrateAdminOperations.Result.DisallowedId(".copy"), CrateAdminOperations.clone("gold", ".copy"))

        assertEquals(setOf("gold.yml"), crateFileNames())
    }

    @Test
    fun `the crate manager create prompt refuses an id that starts with a dot and writes no file`() = runTest {
        crateManager()
        val player = mockk<Player>(relaxed = true)
        mockkObject(EditorPromptSupport, GuiSounds)
        coEvery { EditorPromptSupport.prompt(any(), any(), any(), any(), any()) } returns " .gold "
        every { GuiSounds.denied(any()) } returns Unit

        CrateManagerGui(backFactory = null).promptCreate(GuiClickContext(player, mockk(relaxed = true), 36, ClickType.LEFT))

        assertEquals(setOf("gold.yml"), crateFileNames())
        verify { GuiSounds.denied(player) }
        verifyRefused(player, ".gold")
    }

    private fun verifyRefused(target: CommandSender, crateId: String) {
        verify(exactly = 1) {
            messages.send(target, MessageKeys.CRATE_INVALID_ID, mapOf("crate" to crateId, "max" to 64))
        }
    }

    private fun crateFileNames(): Set<String> =
        Files.list(cratesDir).use { files -> files.map { it.name }.toList().toSet() }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(CrateProbabilityCommand.node())
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    private fun crateManager(): CrateManager {
        Files.writeString(cratesDir.resolve("gold.yml"), goldYaml)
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
