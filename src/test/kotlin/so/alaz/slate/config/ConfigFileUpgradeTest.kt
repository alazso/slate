package so.alaz.slate.config

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.util.logging.Logger
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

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
        assertEquals(2, manager.current.configVersion)
        assertArrayEquals(previous, Files.readAllBytes(dataFolder.resolve("config.yml.v1.bak")))

        val before = yaml(previous)
        val shipped = yaml(resource("config.yml"))
        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(2, upgraded.get("config-version"))
        assertFalse(upgraded.contains("cluster"), "cluster")
        assertFalse(upgraded.contains("currency.ledger"), "currency.ledger")
        assertFalse(String(Files.readAllBytes(configFile), Charsets.UTF_8).contains("ledger", ignoreCase = true))
        for (path in shipped.getKeys(true)) {
            assertTrue(upgraded.contains(path, true), path)
            val source = if (before.contains(path, true) && path !in replacedComments) before else shipped
            assertEquals(source.getComments(path), upgraded.getComments(path), path)
            assertEquals(source.getInlineComments(path), upgraded.getInlineComments(path), path)
        }
        val kept = before.getKeys(true).filterNot {
            before.isConfigurationSection(it) || it == "config-version" || it.startsWith("cluster") ||
                it.startsWith("currency.ledger")
        }
        for (path in kept) {
            assertEquals(before.get(path), upgraded.get(path), path)
        }

        val saved = Files.readAllBytes(configFile)
        assertTrue(manager.load().isValid)
        assertArrayEquals(saved, Files.readAllBytes(configFile))
        assertFalse(Files.exists(dataFolder.resolve("config.yml.v2.bak")))
    }

    @Test
    fun `the upgrade keeps a currency comment the owner wrote`() {
        val previous = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
        val edited = previous.replace("# auto = Ledger first, then Vault, then NoOp.", "# Our server runs on Vault.")
        assertTrue(edited != previous)
        Files.writeString(configFile, edited)

        assertTrue(ConfigManager(plugin()).load().isValid)

        val upgraded = yaml(Files.readAllBytes(configFile))
        assertEquals(listOf("Our server runs on Vault."), upgraded.getComments("currency.default-provider"))
        assertEquals(
            yaml(resource("config.yml")).getComments("currency.default-currency"),
            upgraded.getComments("currency.default-currency"),
        )
    }

    @Test
    fun `a missing config yml is written from the jar`() {
        val manager = ConfigManager(plugin())

        assertTrue(manager.load().isValid)
        assertArrayEquals(resource("config.yml"), Files.readAllBytes(configFile))
        assertEquals(2, manager.current.configVersion)
    }

    @Test
    fun `a config yml newer than this build is refused with its version and the supported one and left as it is`() {
        val newer = String(resource("upgrade/0.6.0/config.yml"), Charsets.UTF_8)
            .replace("config-version: 1", "config-version: 3")
            .toByteArray(Charsets.UTF_8)
        Files.write(configFile, newer)

        val manager = ConfigManager(plugin())
        val result = manager.load()

        val error = result.errors.single()
        assertEquals(configFile.toFile().path, error.filePath)
        assertEquals("config.yml is version 3, newer than the version 2 this build knows, so it is not read", error.message)
        assertEquals(PluginConfig(), manager.current)
        assertArrayEquals(newer, Files.readAllBytes(configFile))
        Files.list(dataFolder).use { files -> assertEquals(listOf("config.yml"), files.map { it.fileName.toString() }.toList()) }
    }

    private val replacedComments = setOf("currency.default-provider", "currency.default-currency")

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
