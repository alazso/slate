package so.alaz.slate.gui.editor

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.util.logging.Logger
import kotlin.streams.asSequence
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.testCrateWriter
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class EditorConflictTest {
    private val tempDir = Files.createTempDirectory("slate-editor-conflict-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val versionsDir = tempDir.resolve(CrateManager.VERSIONS_FOLDER)
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val player = mockk<Player>(relaxed = true)
    private val guiService = mockk<GuiService>()
    private val opened = mutableListOf<SlateGui>()
    private var refreshes = 0

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `editing a crate by hand while its editor is open makes the editor save report a conflict instead of overwriting`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, crateYaml("Hand"))

        assertFalse(GeneralMutationSupport.promptName(clickContext(), "alpha"))

        assertEquals(crateYaml("Hand"), Files.readString(crateFile))
        assertEquals("Alpha", manager.byId("alpha")?.name)
        assertTrue(opened.single() is EditorConflictGui, opened.toString())
        assertEquals(0, refreshes)
        verify(exactly = 0) { messages.sendActionBar(player, "messages.gui.editor.general.name_updated", any()) }
    }

    @Test
    fun `overwrite writes the change of the editor over the hand edit and keeps the hand edit as a version`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, crateYaml("Hand"))
        GeneralMutationSupport.promptName(clickContext(), "alpha")
        val conflict = opened.single() as EditorConflictGui

        conflict.overwrite(clickContext())

        assertEquals("Editor", manager.byId("alpha")?.name)
        assertTrue(Files.readString(crateFile).contains("name: Editor"), Files.readString(crateFile))
        assertEquals(listOf(crateYaml("Hand")), versions())
        assertTrue(opened.last() is CrateEditorGui, opened.toString())
        assertEquals(1, refreshes)
    }

    @Test
    fun `reload from disk loads the hand edit and drops the change of the editor`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, crateYaml("Hand"))
        GeneralMutationSupport.promptName(clickContext(), "alpha")
        val conflict = opened.single() as EditorConflictGui

        conflict.reload(clickContext())

        assertEquals("Hand", manager.byId("alpha")?.name)
        assertEquals(crateYaml("Hand"), Files.readString(crateFile))
        assertEquals(emptyList<String>(), versions())
        assertTrue(opened.last() is CrateEditorGui, opened.toString())
        assertEquals(1, refreshes)
    }

    @Test
    fun `an overwrite that finds the file changed again offers the choice again`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, crateYaml("Hand"))
        GeneralMutationSupport.promptName(clickContext(), "alpha")
        val conflict = opened.single() as EditorConflictGui
        Files.writeString(crateFile, crateYaml("Again"))

        conflict.overwrite(clickContext())

        assertEquals(crateYaml("Again"), Files.readString(crateFile))
        assertEquals("Alpha", manager.byId("alpha")?.name)
        assertEquals(2, opened.size)
        assertTrue(opened.last() is EditorConflictGui, opened.toString())
    }

    @Test
    fun `a draft editor showing a crate reloaded since it opened reports a conflict`() = runTest {
        val manager = editorWithInput("Editor")
        val shown = requireNotNull(manager.byId("alpha"))
        Files.writeString(crateFile, crateYaml("Reloaded"))
        manager.reload()
        val edit = requireNotNull(EditorCrateAccess.edit("alpha", shown))
        edit.yaml.set("key.name", "Draft")

        assertFalse(EditorCrateAccess.save(player, edit) { KeyEditorGui(it) })

        assertEquals(crateYaml("Reloaded"), Files.readString(crateFile))
        assertTrue(opened.single() is EditorConflictGui, opened.toString())
    }

    @Test
    fun `reload from disk loads the crate file from disk and writes nothing`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, crateYaml("Hand"))

        assertTrue(EditorCrateAccess.reloadFromDisk(player, "alpha"))

        assertEquals("Hand", manager.byId("alpha")?.name)
        assertEquals(emptyList<String>(), versions())
        verify(exactly = 0) { messages.send(player, any(), any()) }
    }

    @Test
    fun `reload from disk of a crate file that no longer loads says it did not load and not that it was written`() = runTest {
        val manager = editorWithInput("Editor")
        Files.writeString(crateFile, "name: [unclosed\n")

        assertFalse(EditorCrateAccess.reloadFromDisk(player, "alpha"))

        assertEquals("Alpha", manager.byId("alpha")?.name)
        assertEquals("name: [unclosed\n", Files.readString(crateFile))
        verify {
            messages.send(
                player,
                MessageKeys.GUI_EDITOR_CONFLICT_RELOAD_FAILED,
                match { it["crate"] == "alpha" && it["file"] == "crates/alpha.yml" && it["reason"] != null },
            )
        }
        verify(exactly = 0) { messages.send(player, MessageKeys.CRATE_WRITE_NOT_LOADED, any()) }
    }

    @Test
    fun `an editor save reloads the crate and refreshes the chance placeholders and displays`() = runTest {
        val manager = editorWithInput("Shiny")

        assertTrue(GeneralMutationSupport.promptName(clickContext(), "alpha"))

        assertEquals("Shiny", manager.byId("alpha")?.name)
        assertTrue(Files.readString(crateFile).contains("name: Shiny"), Files.readString(crateFile))
        assertEquals(1, refreshes)
        assertEquals(emptyList<SlateGui>(), opened)
    }

    private fun editorWithInput(input: String): CrateManager {
        Files.createDirectories(crateFile.parent)
        Files.writeString(crateFile, crateYaml("Alpha"))
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()

        mockkObject(SlateAPI, EditorPromptSupport, GuiSounds)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.guiService() } returns guiService
        every { SlateAPI.crateWriter() } returns testCrateWriter(manager, tempDir) { refreshes++ }
        coEvery { guiService.openGui(player, any()) } answers { opened += secondArg<SlateGui>() }
        coEvery { EditorPromptSupport.prompt(any(), any(), any(), any(), any()) } returns input
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } returns Unit
        return manager
    }

    /** The text of each version in the versions folder. */
    private fun versions(): List<String> {
        if (!Files.isDirectory(versionsDir)) return emptyList()
        return Files.list(versionsDir).use { files ->
            files.asSequence().filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList()
        }
    }

    private fun clickContext() = GuiClickContext(player, mockk(relaxed = true), 27, ClickType.LEFT)

    private fun crateYaml(name: String): String = """
        config-version: 2
        name: $name
        required-keys: 1
        cooldown: 0s
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent() + "\n"
}
