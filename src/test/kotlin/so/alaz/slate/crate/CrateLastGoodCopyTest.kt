package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.Executor
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig

class CrateLastGoodCopyTest {
    private val dataFolder = Files.createTempDirectory("slate-last-good-test")
    private val cratesDir = dataFolder.resolve("crates").also { Files.createDirectories(it) }
    private val gold = cratesDir.resolve("gold.yml")
    private val copy = dataFolder.resolve("backups/crates/last-good/gold.yml")

    @AfterEach
    fun tearDown() {
        dataFolder.toFile().deleteRecursively()
    }

    @Test
    fun `a crate file that loads is kept as its last good copy, written again only when its bytes change`() {
        Files.writeString(gold, goldYaml())
        val manager = manager()

        manager.load()
        assertArrayEquals(Files.readAllBytes(gold), Files.readAllBytes(copy))
        Files.setLastModifiedTime(copy, FileTime.fromMillis(0))

        manager.reload()
        assertEquals(0, Files.getLastModifiedTime(copy).toMillis())

        Files.writeString(gold, goldYaml(name = "Shiny"))
        manager.reload()
        assertArrayEquals(Files.readAllBytes(gold), Files.readAllBytes(copy))
    }

    @Test
    fun `the last good copies are written through the executor given`() {
        Files.writeString(gold, goldYaml())
        val queued = mutableListOf<Runnable>()
        val manager = manager(copies = { queued += it })

        manager.load()

        assertFalse(Files.exists(copy))
        queued.forEach(Runnable::run)
        assertArrayEquals(Files.readAllBytes(gold), Files.readAllBytes(copy))
    }

    @Test
    fun `a restart after a broken hand edit of a crate never saved by Slate loads its last good copy`() {
        Files.writeString(gold, goldYaml())
        manager().load()
        val broken = goldYaml(name = "Gold").replace("required-keys: 1", "required-keys: 0")
        Files.writeString(gold, broken)

        val restarted = manager()
        val summary = restarted.load()

        val outcome = summary.fileOutcomes[gold.toFile().path]
        assertEquals(ReloadFileStatus.RETAINED_LAST_GOOD, outcome?.status)
        assertEquals("gold", outcome?.crateId)
        assertEquals("backups/crates/last-good/gold.yml", outcome?.lastGoodCopy)
        assertTrue(outcome?.details.orEmpty().contains("required-keys must be >= 1"), outcome?.details)
        assertEquals(1, summary.cratesLoaded)
        assertEquals(0, summary.cratesFailed)
        assertEquals("Gold", restarted.byId("gold")?.name)
        assertEquals(1, restarted.byId("gold")?.requiredKeys)
        assertEquals(gold.toFile().path, restarted.filePath("gold"))
        assertEquals(broken, Files.readString(gold))
    }

    @Test
    fun `an edit of a crate served from its last good copy starts from the copy and conflicts with the broken file`() = runTest {
        Files.writeString(gold, goldYaml())
        manager().load()
        Files.writeString(gold, "name: [unclosed\n")

        val restarted = manager()
        restarted.load()
        val edit = requireNotNull(restarted.edit("gold"))
        edit.yaml.set("name", "Edited")
        val result = testCrateWriter(restarted, dataFolder).save(edit)

        assertEquals(CrateContentHash.of(Files.readAllBytes(copy)), edit.baseRevision)
        assertTrue(result is CrateWriter.Result.Conflict, result.toString())
        assertEquals("name: [unclosed\n", Files.readString(gold))
        assertEquals("Gold", restarted.byId("gold")?.name)
    }

    @Test
    fun `a reload after startup does not serve a last good copy`() {
        Files.writeString(gold, goldYaml())
        manager().load()
        Files.writeString(gold, "name: [unclosed\n")

        val restarted = manager()
        val summary = restarted.reload()

        assertEquals(ReloadFileStatus.FAILED, summary.fileOutcomes[gold.toFile().path]?.status)
        assertNull(restarted.byId("gold"))
    }

    @Test
    fun `a broken file with a last good copy that does not load either fails at startup`() {
        Files.writeString(gold, "name: [unclosed\n")
        Files.createDirectories(copy.parent)
        Files.writeString(copy, goldYaml().replace("required-keys: 1", "required-keys: 0"))

        val summary = manager().load()

        val outcome = summary.fileOutcomes[gold.toFile().path]
        assertEquals(ReloadFileStatus.FAILED, outcome?.status)
        assertNull(outcome?.lastGoodCopy)
    }

    @Test
    fun `a file whose crate id another file gives is not served from a last good copy`() {
        Files.writeString(gold, goldYaml())
        manager(recursive = true).load()
        Files.createDirectories(cratesDir.resolve("rare"))
        Files.writeString(cratesDir.resolve("rare/gold.yml"), goldYaml(name = "Rare"))

        val restarted = manager(recursive = true)
        val summary = restarted.load()

        assertEquals(ReloadFileStatus.FAILED, summary.fileOutcomes[gold.toFile().path]?.status)
        assertEquals(ReloadFileStatus.FAILED, summary.fileOutcomes[cratesDir.resolve("rare/gold.yml").toFile().path]?.status)
        assertNull(restarted.byId("gold"))
    }

    @Test
    fun `a crate file deleted by hand loses its last good copy at the next reload, so a later broken file of its id fails`() {
        Files.writeString(gold, goldYaml())
        val manager = manager()
        manager.load()
        assertTrue(Files.exists(copy))

        Files.delete(gold)
        assertEquals(ReloadFileStatus.REMOVED, manager.reload().fileOutcomes[gold.toFile().path]?.status)

        assertFalse(Files.exists(copy))
        Files.writeString(gold, "name: [unclosed\n")
        val restarted = manager()
        assertEquals(ReloadFileStatus.FAILED, restarted.load().fileOutcomes[gold.toFile().path]?.status)
        assertNull(restarted.byId("gold"))
    }

    @Test
    fun `a crate file deleted by hand loses its last good copy when it is read again on its own`() {
        Files.writeString(gold, goldYaml())
        val manager = manager()
        manager.load()
        Files.delete(gold)

        val summary = manager.applyReads(manager.readFiles(listOf(gold.toFile())))

        assertEquals(ReloadFileStatus.REMOVED, summary.fileOutcomes[gold.toFile().path]?.status)
        assertFalse(Files.exists(copy))
    }

    @Test
    fun `the last good copy of an id stays while another crate file of that id is loaded`() {
        val rare = cratesDir.resolve("rare/gold.yml")
        Files.createDirectories(rare.parent)
        Files.writeString(rare, goldYaml(name = "Rare"))
        val manager = manager(recursive = true)
        manager.load()

        Files.delete(rare)
        Files.writeString(gold, goldYaml())
        val summary = manager.reload()

        assertEquals(ReloadFileStatus.REMOVED, summary.fileOutcomes[rare.toFile().path]?.status)
        assertEquals("Gold", manager.byId("gold")?.name)
        assertArrayEquals(Files.readAllBytes(gold), Files.readAllBytes(copy))
    }

    private fun manager(recursive: Boolean = false, copies: Executor = Executor(Runnable::run)): CrateManager {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        return CrateManager(plugin, ConfigValidator(), copies = copies) { PluginConfig(crateScanRecursive = recursive) }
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
    """.trimIndent() + "\n"
}
