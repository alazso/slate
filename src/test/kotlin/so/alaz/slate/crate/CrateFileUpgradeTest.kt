package so.alaz.slate.crate

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.util.logging.Logger
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.admin.CrateAdminOperations
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CrateProbabilityCommand
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.economy.CurrencyAmount
import so.alaz.slate.message.MessageService
import so.alaz.slate.util.LogUtil

class CrateFileUpgradeTest {
    private val tempDir = Files.createTempDirectory("slate-crate-upgrade-test")
    private val cratesDir = tempDir.resolve("crates").also { Files.createDirectories(it) }
    private val plugin = mockk<SlatePlugin>().also {
        every { it.dataFolder } returns tempDir.toFile()
        every { it.logger } returns Logger.getAnonymousLogger()
    }

    @AfterEach
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a 0_6_0 crate set loads as the current version with the previous file of each kept`() {
        val before = shippedCrates.associateWith { resource("upgrade/0.6.0/crates/$it") }
        before.forEach { (name, bytes) -> Files.write(cratesDir.resolve(name), bytes) }

        val manager = manager()
        val summary = manager.reload()

        assertEquals(shippedCrates.size, summary.cratesLoaded)
        assertEquals(0, summary.filesFailed)
        before.forEach { (name, bytes) ->
            assertArrayEquals(bytes, Files.readAllBytes(cratesDir.resolve("$name.v0.bak")), name)
            val original = yaml(bytes)
            val upgraded = yaml(Files.readAllBytes(cratesDir.resolve(name)))
            assertEquals(1, upgraded.get("config-version"), name)
            assertFalse(upgraded.contains("crate-version"), name)
            val values = original.getKeys(true).filterNot { original.isConfigurationSection(it) || it == "crate-version" }
            for (path in values) {
                assertEquals(original.get(path), upgraded.get(path), "$name $path")
            }
            assertEquals(1, manager.byId(name.removeSuffix(".yml"))?.crateVersion, name)
        }

        val upgradedFiles = shippedCrates.associateWith { Files.readAllBytes(cratesDir.resolve(it)) }
        assertEquals(shippedCrates.size, manager.reload().filesUpdated)
        upgradedFiles.forEach { (name, bytes) -> assertArrayEquals(bytes, Files.readAllBytes(cratesDir.resolve(name)), name) }
    }

    @Test
    fun `the upgrade from version 0 keeps multi-byte UTF-8 text and the previous file byte for byte`() {
        val file = cratesDir.resolve("alpha.yml")
        val displayName = "Nebula \u2014 Vault \u00e9\u4e2d"
        val comment = "# Shown in menus \u2014 the crate title"
        val before = ("crate-version: 1\n$comment\n" + crateYaml().replace("name: Alpha", "name: $displayName"))
            .toByteArray(Charsets.UTF_8)
        Files.write(file, before)

        val manager = manager()
        val summary = manager.reload()

        assertEquals(0, summary.filesFailed)
        assertArrayEquals(before, Files.readAllBytes(cratesDir.resolve("alpha.yml.v0.bak")))
        val upgradedText = String(Files.readAllBytes(file), Charsets.UTF_8)
        assertTrue(upgradedText.contains(comment), upgradedText)
        val upgraded = yaml(Files.readAllBytes(file))
        assertEquals(1, upgraded.get("config-version"))
        assertEquals(displayName, upgraded.getString("name"))
        assertEquals(displayName, manager.byId("alpha")?.name)
    }

    @Test
    fun `a crate file newer than this build is refused with its version and the supported one and left as it is`() {
        val file = cratesDir.resolve("alpha.yml")
        val newer = (crateYaml() + "\nconfig-version: 2\n").toByteArray(Charsets.UTF_8)
        Files.write(file, newer)

        val manager = manager()
        val summary = manager.reload()

        assertEquals(1, summary.filesFailed)
        assertEquals(
            "config-version is 2, newer than the version 1 this build knows, so the file is not read",
            summary.fileOutcomes[file.toFile().path]?.details,
        )
        assertNull(manager.byId("alpha"))
        assertArrayEquals(newer, Files.readAllBytes(file))
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml.v0.bak")))
    }

    @Test
    fun `the upgrade from version 0 leaves currency amounts as written`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(
            file,
            crateYaml().replace("    items:\n      - DIAMOND", "    grants:\n      - type: currency\n        provider: vault\n        currency: money\n        amount: 250") +
                "\ncosts:\n  - type: currency\n    provider: vault\n    currency: money\n    amount: 1500\n",
        )

        val manager = manager()
        manager.reload()

        val upgraded = YamlConfiguration.loadConfiguration(file.toFile())
        assertEquals(1500, upgraded.getMapList("costs").single()["amount"])
        assertEquals(250, upgraded.getMapList("prizes.p1.grants").single()["amount"])
        val crate = checkNotNull(manager.byId("alpha"))
        assertEquals(CurrencyAmount.ofMinorUnits(1500), (crate.costs.single() as CrateCost.CurrencyCost).amount)
        assertEquals(
            CurrencyAmount.ofMinorUnits(250),
            (crate.prizes.single().grants.single() as PrizeGrant.CurrencyGrant).amount,
        )
    }

    @Test
    fun `a crate in a subfolder keeps the id of its file name and files with one name all fail`() {
        writeCurrent("rare/silver.yml")
        writeCurrent("a/gold.yml")
        writeCurrent("b/gold.yml")

        val manager = manager(recursive = true)
        val summary = manager.reload()

        assertNotNull(manager.byId("silver"))
        assertEquals(ReloadFileStatus.UPDATED, summary.fileOutcomes[path("rare/silver.yml")]?.status)
        assertNull(manager.byId("gold"))
        for (name in listOf("a/gold.yml", "b/gold.yml")) {
            val outcome = summary.fileOutcomes[path(name)]
            assertEquals(ReloadFileStatus.FAILED, outcome?.status, name)
            assertEquals(
                "the crate id gold comes from more than one file (a/gold.yml, b/gold.yml); give each crate file its own name",
                outcome?.details,
                name,
            )
        }
        assertEquals(2, summary.cratesFailed)
    }

    @Test
    fun `crate files and folders whose names start with a dot are neither loaded nor found by id`() {
        writeCurrent(".hidden/hid.yml")
        writeCurrent(".dot.yml")
        writeCurrent("rare/silver.yml")

        val manager = manager(recursive = true)
        val summary = manager.reload()

        assertNotNull(manager.byId("silver"))
        assertNull(manager.byId("hid"))
        assertEquals(setOf(path("rare/silver.yml")), summary.fileOutcomes.keys)

        val configManager = mockk<ConfigManager>()
        every { configManager.current } returns PluginConfig(crateScanRecursive = true)
        mockkObject(SlateAPI)
        try {
            every { SlateAPI.plugin() } returns plugin
            every { SlateAPI.configManager() } returns configManager
            assertEquals(cratesDir.resolve("rare/silver.yml"), ProbabilityCommandSupport.findCrateFile("silver")?.toPath())
            assertNull(ProbabilityCommandSupport.findCrateFile("hid"))
            assertNull(ProbabilityCommandSupport.findCrateFile(".dot"))
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `an exception from the validator fails the file and is logged and reported under reload`() {
        writeCurrent("alpha.yml")
        val validator = mockk<ConfigValidator>()
        val failure = IllegalArgumentException("boom")
        every { validator.validate(any(), any()) } throws failure
        mockkObject(LogUtil)
        try {
            val summary = CrateManager(plugin, validator) { PluginConfig() }.reload()

            val outcome = summary.fileOutcomes[path("alpha.yml")]
            assertEquals(ReloadFileStatus.FAILED, outcome?.status)
            assertEquals("boom", outcome?.details)
            verify(exactly = 1) { LogUtil.error("reload", any(), failure) }
        } finally {
            unmockkObject(LogUtil)
        }
    }

    @Test
    fun `a loaded crate keeps its version when a second file takes its name`() {
        writeCurrent("a/gold.yml")
        val manager = manager(recursive = true)
        manager.reload()
        val loaded = manager.byId("gold")

        writeCurrent("b/gold.yml", displayName = "Other Gold")
        val summary = manager.reload()

        assertEquals(ReloadFileStatus.RETAINED_LAST_GOOD, summary.fileOutcomes[path("a/gold.yml")]?.status)
        assertEquals(ReloadFileStatus.FAILED, summary.fileOutcomes[path("b/gold.yml")]?.status)
        assertEquals(loaded, manager.byId("gold"))
    }

    @Test
    fun `bundled crate files are current and are not rewritten`() {
        val bundled = shippedCrates.associateWith { resource("crates/$it") }
        bundled.forEach { (name, bytes) -> Files.write(cratesDir.resolve(name), bytes) }

        val summary = manager().reload()

        assertEquals(shippedCrates.size, summary.cratesLoaded)
        bundled.forEach { (name, bytes) ->
            assertEquals(1, yaml(bytes).get("config-version"), name)
            assertArrayEquals(bytes, Files.readAllBytes(cratesDir.resolve(name)), name)
        }
        Files.list(cratesDir).use { files -> assertTrue(files.noneMatch { it.fileName.toString().endsWith(".bak") }) }
    }

    @Test
    fun `crate files the editor and the create command write carry the current config-version`() {
        val manager = manager()
        val sender = mockk<CommandSender>(relaxed = true)
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        every { sender.hasPermission(any<String>()) } returns true
        mockkObject(SlateAPI)
        try {
            every { SlateAPI.plugin() } returns plugin
            every { SlateAPI.configManager() } returns null
            every { SlateAPI.crateManager() } returns manager
            every { SlateAPI.messageService() } returns mockk<MessageService>(relaxed = true)

            assertEquals(CrateAdminOperations.Result.Ok("beta"), CrateAdminOperations.createDefault("beta"))
            val dispatcher = CommandDispatcher<CommandSourceStack>()
            dispatcher.root.addChild(CrateProbabilityCommand.node())
            assertEquals(1, dispatcher.execute("crate create gamma", source))
        } finally {
            unmockkObject(SlateAPI)
        }

        for (id in listOf("beta", "gamma")) {
            val created = YamlConfiguration.loadConfiguration(cratesDir.resolve("$id.yml").toFile())
            assertEquals(1, created.get("config-version"), id)
            assertFalse(created.contains("crate-version"), id)
            assertFalse(Files.exists(cratesDir.resolve("$id.yml.v0.bak")), id)
            assertNotNull(manager.byId(id), id)
        }
    }

    private fun manager(recursive: Boolean = false) =
        CrateManager(plugin, ConfigValidator()) { PluginConfig(crateScanRecursive = recursive) }

    private fun writeCurrent(fileName: String, displayName: String = "Alpha") {
        val file = cratesDir.resolve(fileName)
        Files.createDirectories(file.parent)
        Files.writeString(file, "config-version: 1\n" + crateYaml().replace("name: Alpha", "name: $displayName"))
    }

    private fun path(name: String): String = cratesDir.resolve(name).toFile().path

    private fun resource(path: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(path)) { "Missing resource $path" }.use { it.readBytes() }

    private fun yaml(bytes: ByteArray): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(String(bytes, Charsets.UTF_8)) }

    private fun crateYaml(): String = """
        name: Alpha
        requiredKeys: 1
        cooldown: 0s
        key:
          material: TRIPWIRE_HOOK
        prizes:
          p1:
            weight: 1
            items:
              - DIAMOND
    """.trimIndent()

    private val shippedCrates = listOf(
        "deepsea_slots.yml",
        "gilded_jackpot.yml",
        "inferno_cache.yml",
        "nebula_vault.yml",
        "shadow_contract.yml",
        "verdant_choice.yml",
    )
}
