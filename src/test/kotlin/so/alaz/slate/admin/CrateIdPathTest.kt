package so.alaz.slate.admin

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.streams.asSequence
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
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.ProbabilityCommandSupport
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

/**
 * Crate ids typed in the crate editor, run against a real folder tree:
 * `<root>/plugins/Slate/crates` with a `sub` subfolder and a crate `gold`, beside `<root>/plugins/Slate/config.yml` and
 * `<root>/plugins/LuckPerms/config.yml`.
 */
class CrateIdPathTest {
    private val root = Files.createTempDirectory("slate-crate-id-path-test")
    private val dataFolder = root.resolve("plugins/Slate")
    private val cratesDir = dataFolder.resolve("crates")
    private val luckPermsConfig = root.resolve("plugins/LuckPerms/config.yml")
    private val slateConfig = dataFolder.resolve("config.yml")
    private val messages = mockk<SlateMessages>(relaxed = true)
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
        root.toFile().deleteRecursively()
    }

    @Test
    fun `an id holding a character Brigadier's word argument refuses is refused`() {
        for (id in listOf("sub/gold", "sub\\gold", "gold crate", "gold:v2", "gold*", "göld", "")) {
            assertFalse(ProbabilityCommandSupport.isAllowedCrateId(id), id)
        }
        for (id in listOf("gold", "Gold_2", "gold-v2", "gold+1", "gold.v2", "gold..v2")) {
            assertTrue(ProbabilityCommandSupport.isAllowedCrateId(id), id)
        }
    }

    @Test
    fun `an id whose crate file resolves outside the crates folder is refused`() {
        Files.createDirectories(cratesDir.resolve("sub"))
        val crates = cratesDir.toFile()

        assertTrue(ProbabilityCommandSupport.isAllowedCrateId("gold", crates))
        assertTrue(ProbabilityCommandSupport.isAllowedCrateId("gold", crates, File(crates, "sub")))
        assertTrue(ProbabilityCommandSupport.isAllowedCrateId("gold", crates, File(crates, "sub/..")))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId("gold", crates, dataFolder.toFile()))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId("gold", crates, File(crates, "sub/../..")))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId("config", crates, luckPermsConfig.parent.toFile()))
        assertFalse(ProbabilityCommandSupport.isAllowedCrateId("crates", crates, dataFolder.toFile()))
    }

    @Test
    fun `createDefault and clone refuse an id with a slash and write no file`() {
        assertRefusedEverywhere("sub/gold2", "sub/../../config", "sub/../../../LuckPerms/config", "sub/../../../LuckPerms/new")
    }

    @Test
    fun `createDefault and clone refuse an id with a backslash and write no file`() {
        assertRefusedEverywhere("sub\\gold2", "sub\\..\\..\\config", "sub\\..\\..\\..\\LuckPerms\\config")
    }

    @Test
    fun `createDefault and clone refuse an id with a dot-dot segment and write no file`() {
        assertRefusedEverywhere("..", "sub/..", "sub/../gold2", "../crates/gold2", "..\\LuckPerms\\config")
    }

    @Test
    fun `the crate manager create and clone prompts refuse an id that leaves the crates folder and write no file`() = runTest {
        val manager = crateManager()
        val gold = requireNotNull(manager.byId("gold"))
        val player = mockk<Player>(relaxed = true)
        mockkObject(EditorPromptSupport, GuiSounds)
        every { GuiSounds.denied(any()) } returns Unit
        val gui = CrateManagerGui(backFactory = null)

        for (id in listOf("sub/../../../LuckPerms/config", "sub\\..\\..\\..\\LuckPerms\\config")) {
            val before = snapshot()
            coEvery { EditorPromptSupport.prompt(any(), any(), any(), any(), any()) } returns " $id "

            gui.promptCreate(GuiClickContext(player, mockk(relaxed = true), 36, ClickType.LEFT))
            gui.promptClone(GuiClickContext(player, mockk(relaxed = true), 10, ClickType.RIGHT), gold)

            assertEquals(before, snapshot(), id)
            verifyRefused(player, id, times = 2)
        }
        verify(exactly = 4) { GuiSounds.denied(player) }
        assertNotNull(manager.byId("gold"))
    }

    @Test
    fun `createDefault and clone still accept an id that stays in the crates folder`() = runTest {
        val manager = crateManager()

        assertEquals(CrateAdminOperations.Result.Ok("gold+2"), CrateAdminOperations.createDefault("gold+2"))
        assertEquals(CrateAdminOperations.Result.Ok("gold.v2"), CrateAdminOperations.clone("gold", "gold.v2"))

        assertTrue(Files.isRegularFile(cratesDir.resolve("gold+2.yml")))
        assertTrue(Files.isRegularFile(cratesDir.resolve("gold.v2.yml")))
        assertNotNull(manager.byId("gold+2"))
        assertNotNull(manager.byId("gold.v2"))
    }

    /**
     * Asserts that `createDefault` and `clone` from `gold` return [CrateAdminOperations.Result.DisallowedId] for each of
     * [ids], and that no file or folder under the test root is created, changed or removed.
     */
    private fun assertRefusedEverywhere(vararg ids: String) = runTest {
        val manager = crateManager()
        for (id in ids) {
            val before = snapshot()

            assertEquals(CrateAdminOperations.Result.DisallowedId(id), CrateAdminOperations.createDefault(id), id)
            assertEquals(CrateAdminOperations.Result.DisallowedId(id), CrateAdminOperations.clone("gold", id), id)

            assertEquals(before, snapshot(), id)
        }
        assertNotNull(manager.byId("gold"))
    }

    /** Every file and folder under the test root, by its path relative to the root, with a file's bytes and time. */
    private fun snapshot(): Map<String, String> =
        Files.walk(root).use { paths ->
            paths.asSequence().associate { path -> root.relativize(path).toString().replace('\\', '/') to describe(path) }
        }

    private fun describe(path: Path): String =
        if (path.isDirectory()) "dir"
        else "file ${Files.getLastModifiedTime(path).toMillis()} ${path.readBytes().contentToString()}"

    private fun verifyRefused(target: CommandSender, crateId: String, times: Int) {
        verify(exactly = times) {
            messages.send(target, MessageKeys.CRATE_INVALID_ID, mapOf("crate" to crateId, "max" to 64))
        }
    }

    private fun crateManager(): CrateManager {
        Files.createDirectories(cratesDir.resolve("sub"))
        Files.writeString(cratesDir.resolve("gold.yml"), goldYaml)
        Files.writeString(slateConfig, "config-version: 2\n")
        Files.createDirectories(luckPermsConfig.parent)
        Files.writeString(luckPermsConfig, "storage-method: h2\n")
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.reload()

        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, dataFolder)
        return manager
    }
}
