package so.alaz.slate.config

import io.mockk.every
import io.mockk.mockk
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
        assertEquals(4, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v1.bak")))

        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(4, upgraded.get("config-version"))
        assertFalse(upgraded.contains("cluster"), "cluster")
        assertFalse(upgraded.contains("currency.ledger"), "currency.ledger")
        assertFalse(String(Files.readAllBytes(configFile), Charsets.UTF_8).contains("ledger", ignoreCase = true))
        for (path in retiredCurrencyKeys) {
            assertFalse(upgraded.contains(path, true), path)
        }
        for (path in shipped.getKeys(true)) {
            assertTrue(upgraded.contains(path, true), path)
            val source = if (before.contains(path, true) && path != "currency.vault.enabled") before else shipped
            assertEquals(source.getComments(path), upgraded.getComments(path), path)
            assertEquals(source.getInlineComments(path), upgraded.getInlineComments(path), path)
        }
        val kept = before.getKeys(true).filterNot {
            before.isConfigurationSection(it) || it == "config-version" || it.startsWith("cluster") ||
                it.startsWith("currency.ledger") || retiredCurrencyKeys.any { key -> it == key || it.startsWith("$key.") }
        }
        for (path in kept) {
            assertEquals(before.get(path), upgraded.get(path), path)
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
        assertEquals(InventoryFull.DROP, manager.current.keys.inventoryFull)
    }

    @Test
    fun `a 0_7_0 config yml gains keys inventory-full with its comment and keeps every value`() {
        val previous = resource("upgrade/0.7.0/config.yml")
        Files.write(configFile, previous)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        assertTrue(result.isValid, result.errors.toString())
        assertEquals(4, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v2.bak")))
        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals("drop", upgraded.get("keys.inventory-full"))
        assertEquals(shipped.getComments("keys.inventory-full"), upgraded.getComments("keys.inventory-full"))
        for (path in before.getKeys(true).filterNot { before.isConfigurationSection(it) || it == "config-version" }) {
            assertEquals(before.get(path), upgraded.get(path), path)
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
        assertEquals(4, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v3.bak")))
        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(20, upgraded.get("backups.crate-versions"))
        assertEquals(shipped.getComments("backups.crate-versions"), upgraded.getComments("backups.crate-versions"))
        for (path in before.getKeys(true).filterNot { before.isConfigurationSection(it) || it == "config-version" }) {
            assertEquals(before.get(path), upgraded.get(path), path)
            assertEquals(before.getComments(path), upgraded.getComments(path), path)
        }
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
        assertEquals(4, manager.current.configVersion)
    }

    @Test
    fun `a config yml newer than this build is refused with its version and the supported one and left as it is`() {
        val newer = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
            .replace("config-version: 1", "config-version: 5")
            .toByteArray(Charsets.UTF_8)
        Files.write(configFile, newer)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        val error = result.errors.single()
        assertEquals(configFile.toFile().path, error.filePath)
        assertEquals("config.yml is version 5, newer than the version 4 this build knows, so it is not read", error.message)
        assertEquals(PluginConfig(), manager.current)
        assertArrayEquals(newer, Files.readAllBytes(configFile))
        Files.list(dataFolder).use { files -> assertEquals(listOf("config.yml"), files.map { it.fileName.toString() }.toList()) }
    }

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
