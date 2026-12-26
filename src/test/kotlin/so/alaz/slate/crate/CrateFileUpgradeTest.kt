package so.alaz.slate.crate

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.math.BigDecimal
import java.nio.file.Files
import java.util.logging.Logger
import kotlinx.coroutines.runBlocking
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
import so.alaz.slate.message.SlateMessages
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
            assertFalse(Files.exists(cratesDir.resolve("$name.v1.bak")), name)
            val original = yaml(bytes)
            val upgradedText = String(Files.readAllBytes(cratesDir.resolve(name)), Charsets.UTF_8)
            val upgraded = yaml(upgradedText.toByteArray(Charsets.UTF_8))
            assertEquals(2, upgraded.get("config-version"), name)
            assertFalse(upgraded.contains("crate-version"), name)
            assertNull(OLD_NAME.find(upgradedText), name)
            val values = original.getKeys(true).filterNot { original.isConfigurationSection(it) || it == "crate-version" }
            for (path in values) {
                val current = CrateFileUpgrades.currentName(path)
                assertEquals(withItemKeysRenamed(original.get(path)), upgraded.get(current), "$name $path")
            }
            assertEquals(2, manager.byId(name.removeSuffix(".yml"))?.crateVersion, name)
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
        assertEquals(2, upgraded.get("config-version"))
        assertEquals(displayName, upgraded.getString("name"))
        assertEquals(displayName, manager.byId("alpha")?.name)
    }

    @Test
    fun `a crate file newer than this build is refused with its version and the supported one and left as it is`() {
        val file = cratesDir.resolve("alpha.yml")
        val newer = (crateYaml() + "\nconfig-version: 3\n").toByteArray(Charsets.UTF_8)
        Files.write(file, newer)

        val manager = manager()
        val summary = manager.reload()

        assertEquals(1, summary.filesFailed)
        assertEquals(
            "config-version is 3, newer than the version 2 this build knows, so the file is not read",
            summary.fileOutcomes[file.toFile().path]?.details,
        )
        assertNull(manager.byId("alpha"))
        assertArrayEquals(newer, Files.readAllBytes(file))
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml.v0.bak")))
    }

    @Test
    fun `the upgrade from version 0 converts currency amounts from minor units with the decimals it is given`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(file, currencyCrate(cost = "1050", grant = "250", secondCost = "1500"))

        val manager = manager(minorUnitDecimals = 2)
        val summary = manager.reload()

        assertEquals(0, summary.filesFailed, summary.fileOutcomes.toString())
        val upgraded = YamlConfiguration.loadConfiguration(file.toFile())
        assertEquals(2, upgraded.get("config-version"), Files.readString(file))
        assertEquals(10.5, upgraded.getMapList("costs")[0]["amount"])
        assertEquals(15, upgraded.getMapList("costs")[1]["amount"])
        assertEquals(2.5, upgraded.getMapList("prizes.p1.grants").single()["amount"])
        val crate = checkNotNull(manager.byId("alpha"))
        val costs = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        assertEquals(0, BigDecimal("10.5").compareTo(costs[0].amount))
        assertEquals(0, BigDecimal("15").compareTo(costs[1].amount))
        assertEquals("costs[1].amount", costs[1].setting)
        val grant = crate.prizes.single().grants.single() as PrizeGrant.CurrencyGrant
        assertEquals(0, BigDecimal("2.5").compareTo(grant.amount))
        assertEquals("prizes.p1.grants[0].amount", grant.setting)
        assertTrue(Files.exists(cratesDir.resolve("alpha.yml.v0.bak")))
    }

    @Test
    fun `a converted crate file is not converted again on the next load`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(file, currencyCrate(cost = "1050", grant = "250"))
        val manager = manager(minorUnitDecimals = 2)
        manager.reload()
        val converted = Files.readAllBytes(file)

        manager.reload()

        assertArrayEquals(converted, Files.readAllBytes(file))
        assertFalse(CrateFileUpgrades.anyOlder(cratesDir, recursive = false))
    }

    @Test
    fun `without decimals the upgrade from version 0 leaves currency amounts as written`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(file, currencyCrate(cost = "12.5", grant = "3"))

        val manager = manager()
        manager.reload()

        val upgraded = YamlConfiguration.loadConfiguration(file.toFile())
        assertEquals(12.5, upgraded.getMapList("costs").single()["amount"])
        assertEquals(3, upgraded.getMapList("prizes.p1.grants").single()["amount"])
        val crate = checkNotNull(manager.byId("alpha"))
        assertEquals(0, BigDecimal("12.5").compareTo((crate.costs.single() as CrateCost.CurrencyCost).amount))
    }

    @Test
    fun `a decimal amount in a version 0 file is truncated to whole minor units and named in a warning`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(file, currencyCrate(cost = "1050.7", grant = "250"))
        mockkObject(LogUtil)
        try {
            manager(minorUnitDecimals = 2).reload()

            verify(exactly = 1) {
                LogUtil.warn(match { it.startsWith("${path("alpha.yml")}: costs[0].amount is 1050.7") && "10.5" in it })
            }
        } finally {
            unmockkObject(LogUtil)
        }
        val upgraded = YamlConfiguration.loadConfiguration(file.toFile())
        assertEquals(10.5, upgraded.getMapList("costs").single()["amount"])
        assertEquals(2.5, upgraded.getMapList("prizes.p1.grants").single()["amount"])
    }

    @Test
    fun `a current crate file is not converted`() {
        val file = cratesDir.resolve("alpha.yml")
        for (version in listOf(1, 2)) {
            Files.writeString(file, "config-version: $version\n" + currencyCrate(cost = "1050", grant = "250"))

            val manager = manager(minorUnitDecimals = 2)
            manager.reload()

            val crate = checkNotNull(manager.byId("alpha"))
            assertEquals(0, BigDecimal("1050").compareTo((crate.costs.single() as CrateCost.CurrencyCost).amount), "$version")
            assertFalse(Files.exists(cratesDir.resolve("alpha.yml.v0.bak")), "$version")
        }
    }

    @Test
    fun `a version 1 crate file is renamed to kebab-case with its values and comments and the previous file kept`() {
        val file = cratesDir.resolve("alpha.yml")
        val before = """
            config-version: 1
            name: Alpha
            # Keys taken per open
            requiredKeys: 2 # two keys
            maxPulls: 40
            allowedWorlds:
              - world
            cooldown: 0s
            requirements:
              regions:
                requireWorldGuard: false
            pity:
              enabled: false
              opensRequired: 10
              guaranteedTier: rare
            key:
              material: TRIPWIRE_HOOK
              # The model of the key
              customItemId: minecraft:ominous_trial_key
              customModelData:
                - 7.0
            prizes:
              p1:
                weight: 1
                broadcast: true
                broadcastMessage: <gold>%player% won
                items:
                  - material: DIAMOND
                    adapter: vanilla
                    itemId: shiny
                    customModelData:
                      - 3.0
                    amount: 2
        """.trimIndent() + "\n"
        Files.writeString(file, before)

        val manager = manager()
        val summary = manager.reload()

        assertEquals(0, summary.filesFailed, summary.fileOutcomes.toString())
        assertEquals(before, Files.readString(cratesDir.resolve("alpha.yml.v1.bak")))
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml.v0.bak")))
        val text = Files.readString(file)
        assertNull(OLD_NAME.find(text), text)
        val upgraded = yaml(text.toByteArray(Charsets.UTF_8))
        assertEquals(2, upgraded.get("config-version"))
        assertEquals(2, upgraded.get("required-keys"))
        assertEquals(listOf("Keys taken per open"), upgraded.getComments("required-keys").map { it?.trim() })
        assertEquals(listOf("two keys"), upgraded.getInlineComments("required-keys").map { it?.trim() })
        assertEquals(40, upgraded.get("max-pulls"))
        assertEquals(listOf("world"), upgraded.getStringList("allowed-worlds"))
        assertEquals(false, upgraded.get("requirements.regions.require-worldguard"))
        assertEquals(10, upgraded.get("pity.opens-required"))
        assertEquals("rare", upgraded.get("pity.guaranteed-tier"))
        assertEquals("minecraft:ominous_trial_key", upgraded.get("key.item-model"))
        assertEquals(listOf("The model of the key"), upgraded.getComments("key.item-model").map { it?.trim() })
        assertEquals(listOf(7.0), upgraded.getList("key.custom-model-data"))
        assertEquals("<gold>%player% won", upgraded.get("prizes.p1.broadcast-message"))
        val item = upgraded.getMapList("prizes.p1.items").single()
        assertEquals(listOf("material", "provider", "item-id", "custom-model-data", "amount"), item.keys.toList())
        assertEquals("vanilla", item["provider"])
        assertEquals("shiny", item["item-id"])

        val crate = checkNotNull(manager.byId("alpha"))
        assertEquals(2, crate.crateVersion)
        assertEquals(2, crate.requiredKeys)
        assertEquals(40, crate.maxPulls)
        assertEquals("minecraft:ominous_trial_key", crate.keyDefinition.customItemId)
        assertEquals(listOf(7.0f), crate.keyDefinition.customModelData)
        assertEquals("<gold>%player% won", crate.prizes.single().broadcastMessage)
        assertEquals(listOf(3.0f), crate.prizes.single().items.single().customModelData)

        val renamed = Files.readAllBytes(file)
        manager.reload()
        assertArrayEquals(renamed, Files.readAllBytes(file))
    }

    @Test
    fun `a version 1 crate file that sets both names keeps the value under the old name and names both values`() {
        val file = cratesDir.resolve("alpha.yml")
        val before = """
            config-version: 1
            name: Alpha
            requiredKeys: 1
            required-keys: 3
            max-pulls: 9
            maxPulls: 5
            allowedWorlds:
              - world
            allowed-worlds:
              - world_nether
            cooldown: 0s
            requirements:
              regions:
                require-worldguard: true
                requireWorldGuard: false
            key:
              material: TRIPWIRE_HOOK
            prizes:
              p1:
                weight: 1
                items:
                  - material: DIAMOND
                    item-id: nexo:ruby
                    itemId: shiny
                    amount: 2
        """.trimIndent() + "\n"
        Files.writeString(file, before)
        mockkObject(LogUtil)
        try {
            val manager = manager()
            val summary = manager.reload()
            assertEquals(0, summary.filesFailed, summary.fileOutcomes.toString())

            val crate = checkNotNull(manager.byId("alpha"))
            assertEquals(1, crate.requiredKeys)
            assertEquals(5, crate.maxPulls)
            assertTrue("world" in crate.allowedWorlds && "world_nether" !in crate.allowedWorlds, crate.allowedWorlds.toString())
            assertNull(crate.prizes.single().items.single().customItem)
            verify(exactly = 1) {
                LogUtil.warn(
                    match {
                        it.startsWith("${path("alpha.yml")}: has settings under old names") &&
                            "requiredKeys to required-keys, with its value 1 in place of the 3 under required-keys" in it &&
                            "maxPulls to max-pulls, with its value 5 in place of the 9 under max-pulls" in it &&
                            "allowedWorlds to allowed-worlds, with its value [world] in place of the [world_nether] under allowed-worlds" in it &&
                            "requirements.regions.requireWorldGuard to requirements.regions.require-worldguard, with its " +
                            "value false in place of the true under requirements.regions.require-worldguard" in it &&
                            "prizes.p1.items[0].itemId to prizes.p1.items[0].item-id, with its value shiny in place of " +
                            "the nexo:ruby under prizes.p1.items[0].item-id" in it &&
                            it.endsWith("the value under the old name, which the previous version of Slate read, is kept")
                    },
                )
            }
        } finally {
            unmockkObject(LogUtil)
        }
        assertEquals(before, Files.readString(cratesDir.resolve("alpha.yml.v1.bak")))
        val text = Files.readString(file)
        assertNull(OLD_NAME.find(text), text)
        val upgraded = yaml(text.toByteArray(Charsets.UTF_8))
        assertEquals(2, upgraded.get("config-version"))
        assertEquals(1, upgraded.get("required-keys"))
        assertEquals(5, upgraded.get("max-pulls"))
        assertEquals(listOf("world"), upgraded.getStringList("allowed-worlds"))
        assertEquals(false, upgraded.get("requirements.regions.require-worldguard"))
        val item = upgraded.getMapList("prizes.p1.items").single()
        assertEquals(listOf("material", "item-id", "amount"), item.keys.toList())
        assertEquals("shiny", item["item-id"])
    }

    @Test
    fun `a current crate file that still uses old names loads them under the new names with a warning that names both`() {
        val file = cratesDir.resolve("alpha.yml")
        val text = "config-version: 2\n" + crateYaml().replace("requiredKeys: 1", "requiredKeys: 3\nmaxPulls: 5\nmax-pulls: 9")
        Files.writeString(file, text)
        mockkObject(LogUtil)
        try {
            val manager = manager()
            assertEquals(0, manager.reload().filesFailed)

            val crate = checkNotNull(manager.byId("alpha"))
            assertEquals(3, crate.requiredKeys)
            assertEquals(9, crate.maxPulls)
            verify(exactly = 1) {
                LogUtil.validationWarning(
                    match {
                        it.keyPath == "requiredKeys" && it.message ==
                            "requiredKeys is the old name of required-keys and is read as required-keys; rename it to required-keys"
                    },
                )
            }
            verify(exactly = 1) {
                LogUtil.validationWarning(
                    match {
                        it.keyPath == "maxPulls" && it.message ==
                            "maxPulls is the old name of max-pulls, which is also set, so maxPulls is ignored; remove maxPulls"
                    },
                )
            }
        } finally {
            unmockkObject(LogUtil)
        }
        assertEquals(text, Files.readString(file))
        assertFalse(Files.exists(cratesDir.resolve("alpha.yml.v1.bak")))
    }

    @Test
    fun `the key section and reward items name the item plugin source, id, model data and model the same way`() {
        val file = cratesDir.resolve("alpha.yml")
        Files.writeString(
            file,
            """
                config-version: 2
                name: Alpha
                key:
                  material: TRIPWIRE_HOOK
                  provider: vanilla
                  item-id: shiny
                  custom-model-data:
                    - 7.0
                  item-model: minecraft:ominous_trial_key
                prizes:
                  p1:
                    weight: 1
                    items:
                      - material: DIAMOND
                        provider: vanilla
                        item-id: shiny
                        custom-model-data:
                          - 3.0
                        item-model: minecraft:heart_of_the_sea
            """.trimIndent() + "\n",
        )

        val manager = manager()
        assertEquals(0, manager.reload().filesFailed)

        val yaml = YamlConfiguration.loadConfiguration(file.toFile())
        val keyNames = yaml.getConfigurationSection("key")!!.getKeys(false) - "material"
        val itemNames = yaml.getMapList("prizes.p1.items").single().keys.map { it.toString() }.toSet() - "material"
        assertEquals(setOf("provider", "item-id", "custom-model-data", "item-model"), keyNames)
        assertEquals(keyNames, itemNames)
        val crate = checkNotNull(manager.byId("alpha"))
        assertEquals("minecraft:ominous_trial_key", crate.keyDefinition.customItemId)
        assertEquals("minecraft:heart_of_the_sea", crate.prizes.single().items.single().itemModel)
        assertEquals(listOf(3.0f), crate.prizes.single().items.single().customModelData)
    }

    @Test
    fun `any older finds a crate file of version 0 and skips dot names and subfolders unless recursive`() {
        assertFalse(CrateFileUpgrades.anyOlder(tempDir.resolve("missing"), recursive = true))
        writeCurrent("alpha.yml")
        assertFalse(CrateFileUpgrades.anyOlder(cratesDir, recursive = true))

        Files.writeString(cratesDir.resolve(".old.yml"), crateYaml())
        assertFalse(CrateFileUpgrades.anyOlder(cratesDir, recursive = true))

        Files.createDirectories(cratesDir.resolve("rare"))
        Files.writeString(cratesDir.resolve("rare/old.yml"), crateYaml())
        assertFalse(CrateFileUpgrades.anyOlder(cratesDir, recursive = false))
        assertTrue(CrateFileUpgrades.anyOlder(cratesDir, recursive = true))

        Files.writeString(cratesDir.resolve("broken.YML"), "config-version: 2\nname: [unclosed\n")
        assertTrue(CrateFileUpgrades.anyOlder(cratesDir, recursive = false))
        assertEquals(listOf("broken.YML"), CrateFileUpgrades.olderFiles(cratesDir, recursive = false))
        assertEquals(listOf("broken.YML", "rare/old.yml"), CrateFileUpgrades.olderFiles(cratesDir, recursive = true))

        Files.writeString(cratesDir.resolve("beta.yml"), "config-version: 1\n" + crateYaml())
        assertEquals(
            listOf("beta.yml", "broken.YML", "rare/old.yml"),
            CrateFileUpgrades.olderFiles(cratesDir, recursive = true),
        )
        assertEquals(
            listOf("broken.YML", "rare/old.yml"),
            CrateFileUpgrades.olderFiles(cratesDir, recursive = true, CrateFileUpgrades.MAJOR_UNITS_VERSION),
        )
    }

    @Test
    fun `upgraded files are the older crate files that are valid yaml, in subfolders only when recursive`() {
        assertEquals(emptyList<String>(), CrateFileUpgrades.upgradedFiles(tempDir.resolve("missing"), recursive = true))
        writeCurrent("alpha.yml")
        Files.writeString(cratesDir.resolve(".old.yml"), crateYaml())
        Files.createDirectories(cratesDir.resolve("rare"))
        Files.writeString(cratesDir.resolve("rare/old.yml"), crateYaml())
        Files.writeString(cratesDir.resolve("broken.YML"), "config-version: 1\nname: [unclosed\n")
        Files.writeString(cratesDir.resolve("beta.yml"), "config-version: 1\n" + crateYaml())
        Files.writeString(cratesDir.resolve("newer.yml"), "config-version: 3\n" + crateYaml())

        assertEquals(listOf("beta.yml"), CrateFileUpgrades.upgradedFiles(cratesDir, recursive = false))
        assertEquals(listOf("beta.yml", "rare/old.yml"), CrateFileUpgrades.upgradedFiles(cratesDir, recursive = true))
        assertEquals(listOf("beta.yml", "broken.YML"), CrateFileUpgrades.olderFiles(cratesDir, recursive = false))
    }

    @Test
    fun `an older crate file not saved as UTF-8 is not among the upgraded files, as the folder saves no upgrade of it`() {
        val latin1 = cratesDir.resolve("latin1.yml")
        Files.write(latin1, ("config-version: 1\n# caf\u00e9\n" + crateYaml()).toByteArray(Charsets.ISO_8859_1))
        val before = Files.readAllBytes(latin1)

        assertEquals(emptyList<String>(), CrateFileUpgrades.upgradedFiles(cratesDir, recursive = false))
        assertFalse(CrateFileUpgrades.upgrades(latin1))
        assertEquals(listOf("latin1.yml"), CrateFileUpgrades.olderFiles(cratesDir, recursive = false))

        manager().reload()
        assertArrayEquals(before, Files.readAllBytes(latin1))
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
            assertEquals(2, yaml(bytes).get("config-version"), name)
            assertNull(OLD_NAME.find(String(bytes, Charsets.UTF_8)), name)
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
            every { SlateAPI.messages() } returns mockk<SlateMessages>(relaxed = true)
            mockCrateWrites(manager, tempDir)

            assertEquals(CrateAdminOperations.Result.Ok("beta"), runBlocking { CrateAdminOperations.createDefault("beta") })
            val dispatcher = CommandDispatcher<CommandSourceStack>()
            dispatcher.root.addChild(CrateProbabilityCommand.node())
            assertEquals(1, dispatcher.execute("crate create gamma", source))
        } finally {
            unmockkObject(SlateAPI)
        }

        for (id in listOf("beta", "gamma")) {
            val created = YamlConfiguration.loadConfiguration(cratesDir.resolve("$id.yml").toFile())
            assertEquals(2, created.get("config-version"), id)
            assertEquals(1, created.get("required-keys"), id)
            assertNull(OLD_NAME.find(Files.readString(cratesDir.resolve("$id.yml"))), id)
            assertFalse(created.contains("crate-version"), id)
            assertFalse(Files.exists(cratesDir.resolve("$id.yml.v0.bak")), id)
            assertNotNull(manager.byId(id), id)
        }
    }

    private fun manager(recursive: Boolean = false, minorUnitDecimals: Int? = null) =
        CrateManager(
            plugin,
            ConfigValidator(),
            CrateAmountUnits(null, AmountConversion(minorUnitDecimals, CrateAmountUnits.DEFAULT_DECIMALS, false)),
        ) { PluginConfig(crateScanRecursive = recursive) }

    /** A crate file of version 0 with the currency cost [cost] and one currency grant of [grant]. */
    private fun currencyCrate(cost: String, grant: String, secondCost: String? = null): String =
        crateYaml().replace(
            "    items:\n      - DIAMOND",
            "    grants:\n      - type: currency\n        provider: vault\n        currency: money\n        amount: $grant",
        ) + "\ncosts:\n  - type: currency\n    amount: $cost\n" +
            secondCost?.let { "  - type: currency\n    provider: default\n    amount: $it\n" }.orEmpty()

    private fun writeCurrent(fileName: String, displayName: String = "Alpha") {
        val file = cratesDir.resolve(fileName)
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            "config-version: 2\n" + crateYaml().replace("requiredKeys:", "required-keys:").replace("name: Alpha", "name: $displayName"),
        )
    }

    /** [value] with each key of an item map in a list renamed to its kebab-case name. */
    private fun withItemKeysRenamed(value: Any?): Any? {
        if (value !is List<*>) return value
        return value.map { item ->
            if (item !is Map<*, *>) return@map item
            item.entries.associate { (key, entry) -> (ITEM_KEYS[key] ?: key) to entry }
        }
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

    private companion object {
        /** A setting written under a name from before crate files of version 2. */
        val OLD_NAME = Regex(
            "(?m)^\\s*(- )?(requiredKeys|maxPulls|allowedWorlds|requireWorldGuard|opensRequired|guaranteedTier|" +
                "providerItemId|customModelData|customItemId|broadcastMessage|adapter|itemId):",
        )

        val ITEM_KEYS = mapOf("adapter" to "provider", "itemId" to "item-id", "customModelData" to "custom-model-data")
    }

    private val shippedCrates = listOf(
        "deepsea_slots.yml",
        "gilded_jackpot.yml",
        "inferno_cache.yml",
        "nebula_vault.yml",
        "shadow_contract.yml",
        "verdant_choice.yml",
    )
}
