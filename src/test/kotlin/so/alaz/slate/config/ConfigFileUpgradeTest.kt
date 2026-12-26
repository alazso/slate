package so.alaz.slate.config

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.time.Duration
import java.util.logging.Logger
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.storage.toStorageSettings
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

class ConfigFileUpgradeTest {
    private val dataFolder = Files.createTempDirectory("slate-config-upgrade-test")
    private val configFile = dataFolder.resolve("config.yml")

    @AfterEach
    fun tearDown() {
        dataFolder.toFile().deleteRecursively()
    }

    @Test
    fun `a 0_6_0 config yml loads as the current version with the shipped keys and the previous file kept`() {
        val previous = resource("upgrade/0.6.0/config.yml")
        Files.write(configFile, previous)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(6, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v1.bak")))

        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(6, upgraded.get("config-version"))
        for (old in renamed.keys) {
            assertFalse(upgraded.contains(old, true), old)
        }
        assertFalse(upgraded.contains("cluster"), "cluster")
        assertFalse(upgraded.contains("currency.ledger"), "currency.ledger")
        assertFalse(String(Files.readAllBytes(configFile), Charsets.UTF_8).contains("ledger", ignoreCase = true))
        for (path in retiredCurrencyKeys) {
            assertFalse(upgraded.contains(path, true), path)
        }
        for (path in shipped.getKeys(true)) {
            assertTrue(upgraded.contains(path, true), path)
            val old = oldName(path)
            val fromBefore = before.contains(old, true) && path != "currency.vault.enabled"
            val (source, sourcePath) = if (fromBefore) before to old else shipped to path
            assertEquals(source.getComments(sourcePath), upgraded.getComments(path), path)
            assertEquals(source.getInlineComments(sourcePath), upgraded.getInlineComments(path), path)
        }
        val kept = before.getKeys(true).filterNot {
            before.isConfigurationSection(it) || it == "config-version" || it.startsWith("cluster") ||
                it.startsWith("currency.ledger") || retiredCurrencyKeys.any { key -> it == key || it.startsWith("$key.") }
        }
        for (path in kept) {
            assertEquals(before.get(path), upgraded.get(newName(path)), path)
        }
        assertEquals("prefer", upgraded.get("database.ssl-mode"))
        assertEquals(2, upgraded.get("database.async-threads"))
        assertEquals(DatabaseSslMode.PREFER, manager.current.database.sslMode)
        assertEquals(2, manager.current.database.asyncThreads)
        assertEquals(true, upgraded.get("metrics.enabled"))
        assertTrue(manager.current.metricsEnabled)

        val saved = Files.readAllBytes(configFile)
        assertTrue(manager.load().isValid)
        assertArrayEquals(saved, Files.readAllBytes(configFile))
        assertFalse(Files.exists(dataFolder.resolve("config.yml.v4.bak")))
        assertFalse(Files.exists(dataFolder.resolve("config.yml.v5.bak")))
        assertFalse(Files.exists(dataFolder.resolve("config.yml.v6.bak")))
        assertEquals(InventoryFull.DROP, manager.current.keys.inventoryFull)
    }

    @Test
    fun `a 0_7_0 config yml gains keys inventory-full with its comment and keeps every value`() {
        val previous = resource("upgrade/0.7.0/config.yml")
        Files.write(configFile, previous)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(6, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v2.bak")))
        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals("drop", upgraded.get("keys.inventory-full"))
        assertEquals(shipped.getComments("keys.inventory-full"), upgraded.getComments("keys.inventory-full"))
        for (path in before.getKeys(true).filterNot { before.isConfigurationSection(it) || it == "config-version" }) {
            assertEquals(before.get(path), upgraded.get(newName(path)), path)
        }
        assertEquals(InventoryFull.DROP, manager.current.keys.inventoryFull)
    }

    @Test
    fun `a 0_8_0 config yml gains backups crate-versions with its comment and keeps every value`() {
        val previous = resource("upgrade/0.8.0/config.yml")
        Files.write(configFile, previous)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(6, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v3.bak")))
        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(20, upgraded.get("backups.crate-versions"))
        assertEquals(shipped.getComments("backups.crate-versions"), upgraded.getComments("backups.crate-versions"))
        for (path in before.getKeys(true).filterNot { before.isConfigurationSection(it) || it == "config-version" }) {
            assertEquals(before.get(path), upgraded.get(newName(path)), path)
            if (path != "database.async-threads") {
                assertEquals(before.getComments(path), upgraded.getComments(newName(path)), path)
            }
        }
        assertEquals(shipped.getComments("database.async-threads"), upgraded.getComments("database.async-threads"))
        assertEquals(BackupsConfig(crateVersions = 20), manager.current.backups)
    }

    @Test
    fun `backups crate-versions set in config yml is the number of versions kept`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        Files.writeString(configFile, shipped.replace("crate-versions: 20", "crate-versions: 5"))

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        assertEquals(5, manager.current.backups.crateVersions)
    }

    @Test
    fun `backups crate-versions outside 1 to 1000 or not a whole number stops the load with an error that names it`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        for (value in listOf("0", "1001", "-3", "2.5", "many")) {
            Files.writeString(configFile, shipped.replace("crate-versions: 20", "crate-versions: $value"))

            val manager = ConfigManager(plugin())
            val result = manager.load()

            val error = result.errors.single()
            assertEquals("backups.crate-versions", error.keyPath, value)
            assertEquals("backups.crate-versions must be a whole number from 1 to 1000", error.message, value)
            assertEquals(PluginConfig(), manager.current, value)
        }
    }

    @Test
    fun `a version 5 config yml gains backups automatic-copies with its comment and keeps every value`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val previous = shipped.replace("config-version: 6", "config-version: 5")
            .replace(Regex("""(?m)^  # How many copies of each kind[\s\S]*?^  automatic-copies: 5\n"""), "")
            .replace("crate-versions: 20", "crate-versions: 7")
            .toByteArray(Charsets.UTF_8)
        assertFalse(yaml(previous).contains("backups.automatic-copies"))
        Files.write(configFile, previous)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(6, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v5.bak")))
        val before = yaml(previous)
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(5, upgraded.get("backups.automatic-copies"))
        assertEquals(
            yaml(resource("config.yml")).getComments("backups.automatic-copies"),
            upgraded.getComments("backups.automatic-copies"),
        )
        for (path in before.getKeys(true).filterNot { before.isConfigurationSection(it) || it == "config-version" }) {
            assertEquals(before.get(path), upgraded.get(path), path)
            assertEquals(before.getComments(path), upgraded.getComments(path), path)
        }
        assertEquals(BackupsConfig(crateVersions = 7, automaticCopies = 5), manager.current.backups)
    }

    @Test
    fun `backups automatic-copies set in config yml is the number of copies kept and the layout copies of sqlite`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        Files.writeString(configFile, shipped.replace("automatic-copies: 5", "automatic-copies: 12"))

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        assertEquals(12, manager.current.backups.automaticCopies)
        val settings = manager.current.database.toStorageSettings(manager.current.backups.automaticCopies)
        assertEquals(StorageSettings.sqlite("slate.db").backupKeep(12), settings)
    }

    @Test
    fun `backups automatic-copies outside 1 to 100 or not a whole number stops the load with an error that names it`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        for (value in listOf("0", "101", "-1", "2.5", "many")) {
            Files.writeString(configFile, shipped.replace("automatic-copies: 5", "automatic-copies: $value"))

            val manager = ConfigManager(plugin())
            val result = manager.load()

            val error = result.errors.single()
            assertEquals("backups.automatic-copies", error.keyPath, value)
            assertEquals("backups.automatic-copies must be a whole number from 1 to 100", error.message, value)
            assertEquals(PluginConfig(), manager.current, value)
        }
    }

    @Test
    fun `keys inventory-full set to virtual credits overflow as virtual keys`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val virtual = shipped.replace("inventory-full: drop", "inventory-full: virtual")
        assertTrue(virtual != shipped)
        Files.writeString(configFile, virtual)

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        assertEquals(InventoryFull.VIRTUAL, manager.current.keys.inventoryFull)
    }

    @Test
    fun `a 0_6_0 config yml on postgres keeps its type and port and connects as 0_6_0 did`() {
        val previous = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
        val onPostgres = previous.replace("type: sqlite", "type: postgres")
        assertTrue(onPostgres != previous)
        Files.writeString(configFile, onPostgres)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals("postgres", upgraded.get("database.type"))
        assertEquals(5432, upgraded.get("database.port"))
        val expected = StorageSettings.server(
            Dialect.POSTGRES,
            StorageSettings.Server.of("localhost", 5432, "slate", "slate", "", StorageSettings.SslMode.PREFER),
        ).pool(StorageSettings.Pool.of(10).connectionTimeout(Duration.ofSeconds(30))).asyncThreads(2)
        assertEquals(expected, manager.current.database.toStorageSettings())
    }

    @Test
    fun `a 0_6_0 config yml with a pool of one connection gets one database thread`() {
        val previous = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
        val onePool = previous.replace("type: sqlite", "type: postgres").replace("poolSize: 10", "poolSize: 1")
        Files.writeString(configFile, onePool)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(1, upgraded.get("database.async-threads"))
        assertEquals(
            yaml(resource("config.yml")).getComments("database.async-threads"),
            upgraded.getComments("database.async-threads"),
        )
        val settings = manager.current.database.toStorageSettings()
        assertEquals(1, settings.asyncThreads())
        assertEquals(1, settings.pool().maxSize())
    }

    @Test
    fun `a database type Slate does not know stops the load with an error that names database type`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val misspelled = shipped.replace("type: sqlite", "type: mysqll")
        assertTrue(misspelled != shipped)
        Files.writeString(configFile, misspelled)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        val error = result.errors.single()
        assertEquals("database.type", error.keyPath)
        assertTrue(error.message.startsWith("database.type "), error.message)
        assertEquals(PluginConfig(), manager.current)
    }

    @Test
    fun `the shipped config yml connects a server type to its default port`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val ports = listOf("mysql", "mariadb", "postgresql").associateWith { type ->
            Files.writeString(configFile, shipped.replace("type: sqlite", "type: $type"))
            val manager = ConfigManager(plugin())
            assertTrue(manager.load().isValid, type)
            manager.current.database.toStorageSettings().server()!!.port()
        }

        assertEquals(mapOf("mysql" to 3306, "mariadb" to 3306, "postgresql" to 5432), ports)
    }

    @Test
    fun `the upgrade removes the vault currency keys and keeps the vault switch the owner set`() {
        val previous = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
        val switchedOff = previous.replace("  vault:\n    enabled: true", "  vault:\n    enabled: false")
        assertTrue(switchedOff != previous)
        Files.writeString(configFile, switchedOff)

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(false, upgraded.get("currency.vault.enabled"))
        assertEquals(setOf("vault", "vault.enabled"), upgraded.getConfigurationSection("currency")!!.getKeys(true))
        assertFalse(manager.current.currency.vaultEnabled)
    }

    @Test
    fun `metrics enabled set to false in config yml switches metrics off`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val metrics = shipped.indexOf("\nmetrics:")
        val switchedOff = shipped.substring(0, metrics) + shipped.substring(metrics).replace("  enabled: true", "  enabled: false")
        assertTrue(switchedOff != shipped)
        Files.writeString(configFile, switchedOff)

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        assertFalse(manager.current.metricsEnabled)
        assertTrue(manager.current.currency.vaultEnabled)
    }

    @Test
    fun `a missing config yml is written from the jar`() {
        val manager = ConfigManager(plugin())

        assertTrue(manager.load().isValid)
        assertArrayEquals(resource("config.yml"), Files.readAllBytes(configFile))
        assertEquals(6, manager.current.configVersion)
    }

    @Test
    fun `a config yml newer than this build is refused with its version and the supported one and left as it is`() {
        val newer = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
            .replace("config-version: 1", "config-version: 7")
            .toByteArray(Charsets.UTF_8)
        Files.write(configFile, newer)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        val error = result.errors.single()
        assertEquals(configFile.toFile().path, error.filePath)
        assertEquals("config.yml is version 7, newer than the version 6 this build knows, so it is not read", error.message)
        assertEquals(PluginConfig(), manager.current)
        assertArrayEquals(newer, Files.readAllBytes(configFile))
        Files.list(dataFolder).use { files -> assertEquals(listOf("config.yml"), files.map { it.fileName.toString() }.toList()) }
    }

    @Test
    fun `a 0_8_0 config yml has each setting renamed to kebab-case and keeps its value`() {
        Files.write(configFile, resource("upgrade/0.8.0/config.yml"))

        val manager = ConfigManager(plugin())
        assertTrue(manager.load().isValid)

        val upgraded = yaml(Files.readAllBytes(configFile))
        for ((old, new) in renamed) {
            assertFalse(upgraded.contains(old, true), old)
            assertTrue(upgraded.contains(new, true), new)
        }
        assertEquals(10, manager.current.maxBulkOpenAmount)
        assertEquals(10, manager.current.database.poolSize)
        assertFalse(String(Files.readAllBytes(configFile), Charsets.UTF_8).contains("poolSize"))
    }

    @Test
    fun `a config yml of the current version that still uses an old name loads it under the new name with a warning that names both`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val oldName = shipped.replace("max-bulk-open-amount: 10", "maxBulkOpenAmount: 7")
            .replace("  pool-size: 10", "  poolSize: 4")
        assertTrue(oldName.contains("maxBulkOpenAmount: 7") && oldName.contains("poolSize: 4"))
        Files.writeString(configFile, oldName)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(7, manager.current.maxBulkOpenAmount)
        assertEquals(4, manager.current.database.poolSize)
        val warning = result.warnings.single { it.keyPath == "maxBulkOpenAmount" }
        assertEquals(
            "maxBulkOpenAmount is the old name of max-bulk-open-amount and is read as max-bulk-open-amount; " +
                "rename it to max-bulk-open-amount",
            warning.message,
        )
        assertTrue(result.warnings.any { it.keyPath == "database.poolSize" && "database.pool-size" in it.message }, result.warnings.toString())
        assertEquals(oldName, Files.readString(configFile))
    }

    @Test
    fun `a config yml that sets a setting under its old and its new name reads the new name and warns that the old one is ignored`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        Files.writeString(configFile, shipped.replace("max-bulk-open-amount: 10", "max-bulk-open-amount: 10\nmaxBulkOpenAmount: 3"))

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(10, manager.current.maxBulkOpenAmount)
        assertEquals(
            "maxBulkOpenAmount is the old name of max-bulk-open-amount, which is also set, so maxBulkOpenAmount is " +
                "ignored; remove maxBulkOpenAmount",
            result.warnings.single { it.keyPath == "maxBulkOpenAmount" }.message,
        )
    }

    @Test
    fun `a version 4 config yml that sets both names keeps the value under the old name and names both values`() {
        val shipped = String(resource("config.yml"), Charsets.UTF_8)
        val both = shipped.replace("config-version: 6", "config-version: 4")
            .replace("max-bulk-open-amount: 10", "max-bulk-open-amount: 10\nmaxBulkOpenAmount: 3")
            .replace("crate-scan-recursive: false", "# Old comment\ncrateScanRecursive: true")
        Files.writeString(configFile, both)

        val manager = ConfigManager(plugin())
        mockkObject(LogUtil)
        try {
            assertTrue(manager.load().isValid)

            verify(exactly = 1) {
                LogUtil.warn(
                    match {
                        it.startsWith("${configFile.toFile().path}: has settings under old names") &&
                            "maxBulkOpenAmount to max-bulk-open-amount, with its value 3 in place of the 10 under " +
                            "max-bulk-open-amount" in it &&
                            "crateScanRecursive to crate-scan-recursive" in it
                    },
                )
            }
        } finally {
            unmockkObject(LogUtil)
        }

        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(6, upgraded.get("config-version"))
        assertFalse(upgraded.contains("maxBulkOpenAmount"))
        assertEquals(3, upgraded.get("max-bulk-open-amount"))
        assertEquals(3, manager.current.maxBulkOpenAmount)
        assertEquals(true, upgraded.get("crate-scan-recursive"))
        assertEquals(listOf("Old comment"), upgraded.getComments("crate-scan-recursive").map { it?.trim() })
        assertTrue(manager.current.crateScanRecursive)
        assertArrayEquals(both.toByteArray(Charsets.UTF_8), Files.readAllBytes(dataFolder.resolve("config.yml.v4.bak")))
    }

    /** The settings renamed to kebab-case at version 5, each old path with its new one. */
    private val renamed = mapOf(
        "broadcastPrefix" to "broadcast-prefix",
        "crateScanRecursive" to "crate-scan-recursive",
        "maxBulkOpenAmount" to "max-bulk-open-amount",
        "database.poolSize" to "database.pool-size",
        "database.connectionTimeoutMs" to "database.connection-timeout-ms",
    )

    private fun newName(path: String): String = renamed[path] ?: path

    private fun oldName(path: String): String = renamed.entries.firstOrNull { it.value == path }?.key ?: path

    private val retiredCurrencyKeys = listOf(
        "currency.default-provider",
        "currency.default-currency",
        "currency.vault.currency-id",
        "currency.vault.currency-name",
        "currency.vault.currency-symbol",
        "currency.vault.decimals",
        "currency.format",
    )

    private fun plugin(): JavaPlugin {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        every { plugin.getResource("config.yml") } answers { javaClass.classLoader.getResourceAsStream("config.yml") }
        return plugin
    }

    private fun resource(path: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(path)) { "Missing test resource $path" }.use { it.readBytes() }

    private fun yaml(bytes: ByteArray): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(String(bytes, Charsets.UTF_8)) }
}
