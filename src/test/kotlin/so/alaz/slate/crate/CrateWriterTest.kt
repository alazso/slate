package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.streams.asSequence
import kotlinx.coroutines.test.runTest
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.taffy.config.AtomicWriter

class CrateWriterTest {
    private val dataFolder = Files.createTempDirectory("slate-crate-writer-test")
    private val cratesDir = dataFolder.resolve("crates").also { Files.createDirectories(it) }
    private val versionsDir = dataFolder.resolve(CrateManager.VERSIONS_FOLDER)
    private val gold = cratesDir.resolve("gold.yml")
    private val silver = cratesDir.resolve("silver.yml")
    private var refreshes = 0

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        ProbabilityVariableService.clearCache()
        dataFolder.toFile().deleteRecursively()
    }

    @Test
    fun `an invalid edit leaves the file unchanged and reports the error`() = runTest {
        val manager = manager()
        val before = Files.readAllBytes(gold)
        val loaded = manager.byId("gold")
        val edit = requireNotNull(manager.edit("gold"))
        edit.yaml.set("required-keys", 0)

        val result = writer(manager).save(edit)

        result as CrateWriter.Result.Invalid
        assertEquals(gold.toFile(), result.file)
        assertTrue(result.reason.contains("required-keys must be >= 1"), result.reason)
        assertArrayEquals(before, Files.readAllBytes(gold))
        assertSame(loaded, manager.byId("gold"))
        assertEquals(emptyList<String>(), versions())
        assertEquals(0, refreshes)
    }

    @Test
    fun `text that is not YAML or not of the current version is refused before it is written`() = runTest {
        val manager = manager()
        val before = Files.readAllBytes(gold)
        val revision = AtomicWriter.revision(before)
        val writer = writer(manager)

        val notYaml = writer.save(gold.toFile(), "name: [unclosed\n", revision)
        val older = writer.save(gold.toFile(), goldYaml(name = "Older").replace("config-version: 2", "config-version: 0"), revision)

        assertTrue(notYaml is CrateWriter.Result.Invalid, notYaml.toString())
        older as CrateWriter.Result.Invalid
        assertEquals("config-version is 0; Slate writes crate files of version 2", older.reason)
        assertArrayEquals(before, Files.readAllBytes(gold))
    }

    @Test
    fun `an edit whose file changed on disk after it started reports a conflict and leaves the file as it is`() = runTest {
        val manager = manager()
        val loaded = manager.byId("gold")
        val edit = requireNotNull(manager.edit("gold"))
        edit.yaml.set("name", "Editor")
        val handEdit = goldYaml(name = "Hand")
        Files.writeString(gold, handEdit)

        val result = writer(manager).save(edit)

        result as CrateWriter.Result.Conflict
        assertEquals(AtomicWriter.revision(handEdit.toByteArray()), result.currentRevision)
        assertEquals(handEdit, Files.readString(gold))
        assertSame(loaded, manager.byId("gold"))
        assertEquals(emptyList<String>(), versions())
        assertEquals(0, refreshes)
    }

    @Test
    fun `a save keeps the file as it was, reloads only its crate and refreshes the chance placeholders and displays`() = runTest {
        val manager = manager()
        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns manager
        val before = Files.readAllBytes(gold)
        val silverCrate = manager.byId("silver")
        val chanceBefore = ProbabilityVariableService.rewardVariables("gold", "p1")
        val edit = requireNotNull(manager.edit("gold"))
        edit.yaml.set("prizes.p2.weight", 3)

        val result = writer(manager).save(edit)

        result as CrateWriter.Result.Saved
        assertEquals(ReloadFileStatus.UPDATED, result.outcome?.status)
        assertEquals(setOf(gold.toFile().path), result.summary.fileOutcomes.keys)
        assertEquals(edit.text(), Files.readString(gold))
        assertEquals(3, manager.byId("gold")?.prizes?.single { it.id == "p2" }?.weight)
        assertSame(silverCrate, manager.byId("silver"))
        assertEquals(1, versions().size)
        assertArrayEquals(before, Files.readAllBytes(versionsDir.resolve(versions().single())))
        assertEquals(1, refreshes)
        val chanceAfter = ProbabilityVariableService.rewardVariables("gold", "p1")
        assertNotEquals(chanceBefore, chanceAfter)
        ProbabilityVariableService.clearCache()
        assertEquals(ProbabilityVariableService.rewardVariables("gold", "p1"), chanceAfter)
    }

    @Test
    fun `a save keeps the comments of the file`() = runTest {
        Files.writeString(gold, "# The gold crate.\n" + goldYaml())
        val manager = manager()
        val edit = requireNotNull(manager.edit("gold"))
        edit.yaml.set("name", "Shiny")

        assertTrue(writer(manager).save(edit) is CrateWriter.Result.Saved)

        assertTrue(Files.readString(gold).startsWith("# The gold crate.\n"), Files.readString(gold))
        assertEquals("Shiny", manager.byId("gold")?.name)
    }

    @Test
    fun `the newest backups crate-versions versions of each file are kept`() = runTest {
        val manager = manager()
        val writer = writer(manager, versions = 2)

        for (name in listOf("One", "Two", "Three", "Four")) {
            val edit = requireNotNull(manager.edit("gold"))
            edit.yaml.set("name", name)
            assertTrue(writer.save(edit) is CrateWriter.Result.Saved, name)
        }

        val kept = versions().map { Files.readString(versionsDir.resolve(it)) }
        assertEquals(2, kept.size)
        assertTrue(kept.any { "name: Two" in it }, kept.toString())
        assertTrue(kept.any { "name: Three" in it }, kept.toString())
        assertEquals("Four", manager.byId("gold")?.name)
    }

    @Test
    fun `create writes a new crate file and refuses one that exists`() = runTest {
        val manager = manager()
        val writer = writer(manager)
        val bronze = cratesDir.resolve("bronze.yml").toFile()
        val goldBefore = Files.readAllBytes(gold)

        val created = writer.create(bronze, goldYaml(name = "Bronze"))
        val taken = writer.create(gold.toFile(), goldYaml(name = "Taken"))
        val invalid = writer.create(cratesDir.resolve("broken.yml").toFile(), goldYaml().replace("required-keys: 1", "required-keys: 0"))

        assertEquals(ReloadFileStatus.UPDATED, (created as CrateWriter.Result.Saved).outcome?.status)
        assertEquals("Bronze", manager.byId("bronze")?.name)
        assertTrue(taken is CrateWriter.Result.Conflict, taken.toString())
        assertArrayEquals(goldBefore, Files.readAllBytes(gold))
        assertTrue(invalid is CrateWriter.Result.Invalid, invalid.toString())
        assertFalse(Files.exists(cratesDir.resolve("broken.yml")))
    }

    @Test
    fun `copy writes the text of a crate file as a new crate`() = runTest {
        val manager = manager()

        val result = writer(manager).copy(gold.toFile(), cratesDir.resolve("gold2.yml").toFile())

        assertTrue(result is CrateWriter.Result.Saved, result.toString())
        assertArrayEquals(Files.readAllBytes(gold), Files.readAllBytes(cratesDir.resolve("gold2.yml")))
        assertNotNull(manager.byId("gold2"))
        assertNotNull(manager.byId("gold"))
    }

    @Test
    fun `delete keeps the file in the versions folder, takes its crate out of effect and drops its last good copy`() = runTest {
        val manager = manager()
        val before = Files.readAllBytes(gold)
        assertTrue(manager.lastGoodCopy("gold").isRegularFile())

        val result = writer(manager).delete(gold.toFile())

        assertEquals(ReloadFileStatus.REMOVED, (result as CrateWriter.Result.Saved).outcome?.status)
        assertFalse(Files.exists(gold))
        assertNull(manager.byId("gold"))
        assertNotNull(manager.byId("silver"))
        assertArrayEquals(before, Files.readAllBytes(versionsDir.resolve(versions().single())))
        assertFalse(Files.exists(manager.lastGoodCopy("gold")))
        assertTrue(manager.lastGoodCopy("silver").isRegularFile())
    }

    @Test
    fun `rename moves the crate to its new id and keeps the old file in the versions folder`() = runTest {
        val manager = manager()
        val before = Files.readAllBytes(gold)
        val target = cratesDir.resolve("platinum.yml")

        val result = writer(manager).rename(gold.toFile(), target.toFile())

        result as CrateWriter.Result.Saved
        assertEquals(target.toFile(), result.file)
        assertEquals(ReloadFileStatus.UPDATED, result.outcome?.status)
        assertEquals(ReloadFileStatus.REMOVED, result.summary.fileOutcomes[gold.toFile().path]?.status)
        assertFalse(Files.exists(gold))
        assertArrayEquals(before, Files.readAllBytes(target))
        assertNull(manager.byId("gold"))
        assertEquals("Gold", manager.byId("platinum")?.name)
        assertArrayEquals(before, Files.readAllBytes(versionsDir.resolve(versions().single())))
        assertFalse(Files.exists(manager.lastGoodCopy("gold")))
        assertArrayEquals(before, Files.readAllBytes(manager.lastGoodCopy("platinum")))
    }

    @Test
    fun `reload of one file loads a hand edit and keeps the crate of a file that does not load`() = runTest {
        val manager = manager()
        val writer = writer(manager)
        val silverCrate = manager.byId("silver")
        Files.writeString(gold, goldYaml(name = "Hand"))

        val loaded = writer.reload(listOf(gold.toFile()))
        Files.writeString(gold, "name: [unclosed\n")
        val broken = writer.reload(listOf(gold.toFile()))

        assertEquals(ReloadFileStatus.UPDATED, loaded.fileOutcomes[gold.toFile().path]?.status)
        assertEquals(ReloadFileStatus.RETAINED_LAST_GOOD, broken.fileOutcomes[gold.toFile().path]?.status)
        assertEquals("Hand", manager.byId("gold")?.name)
        assertSame(silverCrate, manager.byId("silver"))
        assertEquals(2, refreshes)
    }

    @Test
    fun `a reload runs its hook with its files before it reads them, while a hand edit still has its older layout`() =
        runTest {
            val manager = manager()
            val older = goldYaml(name = "Hand").replace("config-version: 2", "config-version: 1")
            Files.writeString(gold, older)
            val seen = mutableListOf<Pair<String, String>>()
            val writer = testCrateWriter(
                manager,
                dataFolder,
                beforeRead = { files -> files.forEach { seen += it.path to Files.readString(it.toPath()) } },
            )

            val loaded = writer.reload(listOf(gold.toFile()))

            assertEquals(listOf(gold.toFile().path to older), seen)
            assertEquals(ReloadFileStatus.UPDATED, loaded.fileOutcomes[gold.toFile().path]?.status)
            assertEquals("Hand", manager.byId("gold")?.name)
            assertTrue(CrateFileUpgrades.olderFiles(cratesDir, recursive = false).isEmpty())
        }

    @Test
    fun `a write that gives a crate the id of another file in effect fails and leaves that crate in effect`() = runTest {
        val manager = manager(recursive = true)
        val rare = cratesDir.resolve("rare").also { Files.createDirectories(it) }.resolve("gold.yml")

        val result = writer(manager).create(rare.toFile(), goldYaml(name = "Rare"))

        assertEquals(ReloadFileStatus.FAILED, (result as CrateWriter.Result.Saved).outcome?.status)
        assertEquals("Gold", manager.byId("gold")?.name)
        assertEquals(gold.toFile().path, manager.filePath("gold"))
    }

    private fun writer(manager: CrateManager, versions: Int = 20): CrateWriter =
        testCrateWriter(manager, dataFolder, versions) { refreshes++ }

    /** The names of the versions in the versions folder, oldest first. */
    private fun versions(): List<String> {
        if (!Files.isDirectory(versionsDir)) return emptyList()
        return Files.list(versionsDir).use { files ->
            files.asSequence().filter(Path::isRegularFile).map { it.name }.sorted().toList()
        }
    }

    private fun manager(recursive: Boolean = false): CrateManager {
        if (!Files.exists(gold)) Files.writeString(gold, goldYaml())
        Files.writeString(silver, goldYaml(name = "Silver"))
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig(crateScanRecursive = recursive) }
        manager.load()
        return manager
    }

    private fun goldYaml(name: String = "Gold"): String = """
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
          p2:
            weight: 1
            items:
              - EMERALD
    """.trimIndent() + "\n"
}
