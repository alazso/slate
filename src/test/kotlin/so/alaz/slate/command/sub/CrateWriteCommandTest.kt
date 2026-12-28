package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.math.BigDecimal
import java.nio.file.Files
import java.time.Instant
import java.util.logging.Logger
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateContentHash
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateState
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.SeasonalWindow
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages

class CrateWriteCommandTest {
    private val tempDir = Files.createTempDirectory("slate-crate-write-command-test")
    private val crateFile = tempDir.resolve("crates").resolve("alpha.yml")
    private val messages = mockk<SlateMessages>(relaxed = true)
    private val sender = mockk<CommandSender>(relaxed = true)

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `set to a value the crate does not load with leaves the file unchanged and tells why`() {
        val manager = crateManager()
        val before = Files.readString(crateFile)

        execute("crate set alpha required-keys 0")

        assertEquals(before, Files.readString(crateFile))
        assertEquals(1, manager.byId("alpha")?.requiredKeys)
        verify {
            messages.send(
                sender,
                MessageKeys.CRATE_WRITE_INVALID,
                match { it["file"] == "crates/alpha.yml" && it["reason"].toString().contains("required-keys must be >= 1") },
            )
        }
        verify(exactly = 0) { messages.send(sender, MessageKeys.CRATE_PATH_SET, any()) }
    }

    @Test
    fun `set, get and unset with an old name act on the setting under its kebab-case name`() {
        val manager = crateManager()

        execute("crate set alpha requiredKeys 3")

        val written = Files.readString(crateFile)
        assertTrue(written.contains("required-keys: 3"), written)
        assertFalse(written.contains("requiredKeys"), written)
        assertEquals(3, manager.byId("alpha")?.requiredKeys)
        verify { messages.send(sender, MessageKeys.CRATE_PATH_SET, match { it["path"] == "required-keys" }) }

        execute("crate get alpha requiredKeys")
        verify { messages.send(sender, MessageKeys.CRATE_PATH_VALUE, match { it["path"] == "required-keys" && it["value"] == "3" }) }

        execute("crate unset alpha requiredKeys")
        assertFalse(Files.readString(crateFile).contains("required-keys"), Files.readString(crateFile))
        assertEquals(1, manager.byId("alpha")?.requiredKeys)
    }

    @Test
    fun `set on a crate whose file changed on disk since it loaded writes nothing and reports a conflict`() {
        val manager = crateManager()
        val handEdit = crateYaml("Hand")
        Files.writeString(crateFile, handEdit)

        execute("crate set alpha requiredKeys 2")

        assertEquals(handEdit, Files.readString(crateFile))
        assertEquals("Alpha", manager.byId("alpha")?.name)
        verify { messages.send(sender, MessageKeys.CRATE_WRITE_CONFLICT, mapOf("file" to "crates/alpha.yml")) }
    }

    @Test
    fun `an archived crate takes no change but one to its state, which restores it`() {
        val manager = crateManager(extra = "state: archived\n")
        val archived = Files.readString(crateFile)

        execute("crate set alpha required-keys 3")
        execute("crate unset alpha cooldown")

        assertEquals(archived, Files.readString(crateFile))
        verify(exactly = 2) { messages.sendTemplate(sender, "<red>{warning}</red>", mapOf("warning" to "Archived crates are immutable."), false) }

        execute("crate set alpha state active")
        assertEquals(CrateState.ACTIVE, manager.byId("alpha")?.lifecycle?.state)

        execute("crate set alpha state archived")
        assertEquals(CrateState.ARCHIVED, manager.byId("alpha")?.lifecycle?.state)
        execute("crate unset alpha state")
        assertEquals(CrateState.ACTIVE, manager.byId("alpha")?.lifecycle?.state)
        assertFalse(Files.readString(crateFile).contains("state:"), Files.readString(crateFile))

        execute("crate set alpha required-keys 3")
        assertEquals(3, manager.byId("alpha")?.requiredKeys)
    }

    @Test
    fun `set writes seasonal windows whose instants have no quotes, and the crate reads them`() {
        val manager = crateManager()

        execute("crate set alpha seasonal.windows [{starts: 2026-12-01T00:00:00Z, ends: 2027-01-06T00:00:00Z}]")
        execute("crate set alpha state seasonal")

        val crate = manager.byId("alpha")
        assertEquals(CrateState.SEASONAL, crate?.lifecycle?.state)
        assertEquals(
            listOf(SeasonalWindow(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-06T00:00:00Z"))),
            crate?.lifecycle?.seasonalWindows,
        )
    }

    @Test
    fun `set gives a reward the currency grants the commands guide writes`() {
        val manager = crateManager()

        execute("crate set alpha prizes.p1.grants [{type: currency, amount: 250.50}]")

        val grants = manager.byId("alpha")?.prizes?.single()?.grants.orEmpty()
        assertEquals(listOf(BigDecimal("250.50")), grants.filterIsInstance<PrizeGrant.CurrencyGrant>().map { it.amount.setScale(2) })
    }

    @Test
    fun `delete keeps the file in the versions folder and takes the crate out of effect`() {
        val manager = crateManager()
        val before = Files.readString(crateFile)

        execute("crate delete alpha --confirm")

        assertFalse(Files.exists(crateFile))
        assertEquals(null, manager.byId("alpha"))
        val versions = Files.list(tempDir.resolve(CrateManager.VERSIONS_FOLDER)).use { files ->
            files.filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList()
        }
        assertEquals(listOf(before), versions)
        verify { messages.send(sender, MessageKeys.CRATE_DELETED, mapOf("crate" to "alpha")) }
    }

    @Test
    fun `unset writes through the writer, keeps the file as it was as a version and reloads the crate`() {
        val manager = crateManager()
        val before = Files.readString(crateFile)

        execute("crate unset alpha cooldown")

        assertFalse(Files.readString(crateFile).contains("cooldown"), Files.readString(crateFile))
        assertTrue(Files.readString(crateFile).contains("name: Alpha"), Files.readString(crateFile))
        val versions = Files.list(tempDir.resolve(CrateManager.VERSIONS_FOLDER)).use { files ->
            files.filter { Files.isRegularFile(it) }.map { Files.readString(it) }.toList()
        }
        assertEquals(listOf(before), versions)
        assertEquals(manager.byId("alpha")?.contentHash, CrateContentHash.of(Files.readAllBytes(crateFile)))
        verify { messages.send(sender, MessageKeys.CRATE_PATH_UNSET, mapOf("path" to "cooldown", "crate" to "alpha")) }
    }

    private fun execute(command: String): Int {
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(CrateProbabilityCommand.node())
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return dispatcher.execute(command, source)
    }

    private fun crateManager(extra: String = ""): CrateManager {
        Files.createDirectories(crateFile.parent)
        Files.writeString(crateFile, crateYaml("Alpha") + extra)
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()

        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.crateManager() } returns manager
        every { SlateAPI.messages() } returns messages
        mockCrateWrites(manager, tempDir)
        return manager
    }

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
