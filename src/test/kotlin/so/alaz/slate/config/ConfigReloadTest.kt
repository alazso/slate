package so.alaz.slate.config

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class ConfigReloadTest {
    @TempDir
    lateinit var dataFolder: Path

    private val configFile: Path get() = dataFolder.resolve("config.yml")

    @Test
    fun `a reload of a config yml with an error keeps the settings in effect and names the error`() {
        writeConfig("max-bulk-open-amount: 10" to "max-bulk-open-amount: 7")
        val manager = loaded()

        writeConfig("max-bulk-open-amount: 10" to "max-bulk-open-amount: 0")
        val result = manager.reload()

        assertFalse(result.applied)
        assertEquals(
            "The reload failed, so the settings in effect stay active and no value read by this reload is used: " +
                "config.yml has an error: max-bulk-open-amount must be >= 1",
            result.failure,
        )
        assertEquals("max-bulk-open-amount", result.validation.errors.single().keyPath)
        assertEquals(7, manager.current.maxBulkOpenAmount)
    }

    @Test
    fun `a reload of a config yml that does not parse keeps the settings in effect and names the error`() {
        val manager = loaded()
        val before = manager.current

        Files.writeString(configFile, "config-version: 6\nmax-bulk-open-amount: [\n")
        val result = manager.reload()

        val failure = checkNotNull(result.failure)
        val lead = "The reload failed, so the settings in effect stay active and no value read by this reload is used: "
        assertTrue(failure.startsWith(lead), failure)
        assertEquals(failure.removePrefix(lead), result.validation.errors.single().message)
        assertEquals(before, manager.current)
    }

    @Test
    fun `a failure message names the first three errors and counts the rest`() {
        val manager = loaded()
        writeConfig(
            "max-bulk-open-amount: 10" to "max-bulk-open-amount: 0",
            "click-cooldown-ms: 100" to "click-cooldown-ms: -1",
            "animation-timeout-seconds: 30" to "animation-timeout-seconds: 0",
            "rows: 4" to "rows: 7",
            "window-seconds: 5" to "window-seconds: 0",
        )

        val result = manager.reload()

        assertEquals(5, result.validation.errors.size)
        assertEquals(
            "config.yml has 5 errors: max-bulk-open-amount must be >= 1; gui.click-cooldown-ms must be >= 0; " +
                "gui.animation-timeout-seconds must be > 0; and 2 more, which the console lists",
            checkNotNull(result.failure).substringAfter("is used: "),
        )
    }

    @Test
    fun `a reload that changes database type waits for a restart and keeps the startup settings`() {
        val manager = loaded()

        writeConfig("type: sqlite" to "type: mysql", "host: localhost" to "host: db.example")
        val changed = manager.reload()

        assertTrue(changed.applied)
        assertNull(changed.failure)
        assertEquals(listOf("database.host", "database.type"), changed.restartPending)
        assertEquals(listOf("database.host", "database.type"), manager.restartPending())
        assertEquals(DatabaseType.SQLITE, manager.startup.database.type)
        assertEquals(DatabaseType.MYSQL, manager.current.database.type)

        writeConfig()
        assertEquals(emptyList<String>(), manager.reload().restartPending)
        assertEquals(DatabaseType.SQLITE, manager.current.database.type)
    }

    @Test
    fun `a reload that changes no database key waits for nothing`() {
        val manager = loaded()

        writeConfig("max-bulk-open-amount: 10" to "max-bulk-open-amount: 3")
        val result = manager.reload()

        assertTrue(result.applied)
        assertEquals(emptyList<String>(), result.restartPending)
        assertEquals(3, manager.current.maxBulkOpenAmount)
    }

    @Test
    fun `a failed reload still names the database keys a reload before it changed`() {
        val manager = loaded()
        writeConfig("type: sqlite" to "type: postgresql")
        manager.reload()

        writeConfig("type: sqlite" to "type: postgresql", "max-bulk-open-amount: 10" to "max-bulk-open-amount: 0")
        val result = manager.reload()

        assertFalse(result.applied)
        assertEquals(listOf("database.type"), result.restartPending)
        assertEquals(DatabaseType.POSTGRES, manager.current.database.type)
    }

    @Test
    fun `debug mode turned on at runtime stays on through a reload of an unchanged file`() {
        val manager = loaded()
        assertFalse(manager.debug.isOn)

        assertTrue(manager.debug.toggle())
        assertTrue(manager.reload().applied)

        assertTrue(manager.debug.isOn)
    }

    @Test
    fun `debug mode turned on at runtime stays on through a reload that fails`() {
        val manager = loaded()
        manager.debug.toggle()

        writeConfig("max-bulk-open-amount: 10" to "max-bulk-open-amount: 0")
        assertFalse(manager.reload().applied)

        assertTrue(manager.debug.isOn)
    }

    @Test
    fun `the debug value of config yml sets debug mode at startup and when a reload reads it changed`() {
        writeConfig("debug: false" to "debug: true")
        val manager = loaded()
        assertTrue(manager.debug.isOn)

        manager.debug.toggle()
        assertTrue(manager.reload().applied)
        assertFalse(manager.debug.isOn)

        writeConfig()
        manager.reload()
        assertFalse(manager.debug.isOn)

        writeConfig("debug: false" to "debug: true")
        manager.reload()
        assertTrue(manager.debug.isOn)
    }

    @Test
    fun `a reload before any load succeeded is refused`() {
        Files.writeString(configFile, "config-version: 6\nmax-bulk-open-amount: 0\n")
        val manager = ConfigManager(plugin())
        assertFalse(manager.load().isValid)

        assertThrows<IllegalStateException> { manager.reload() }
        assertEquals(PluginConfig(), manager.current)
        assertEquals(PluginConfig(), manager.startup)
        assertEquals(emptyList<String>(), manager.restartPending())
    }

    private fun loaded(): ConfigManager {
        if (!Files.exists(configFile)) writeConfig()
        val manager = ConfigManager(plugin())
        val result = manager.load()
        assertTrue(result.isValid, result.errors.toString())
        return manager
    }

    /** Writes the shipped `config.yml` with each pair of [replacements] replaced, failing when one is not found. */
    private fun writeConfig(vararg replacements: Pair<String, String>) {
        var text = String(shippedConfig(), Charsets.UTF_8)
        for ((from, to) in replacements) {
            assertTrue(text.contains(from), from)
            text = text.replaceFirst(from, to)
        }
        Files.writeString(configFile, text)
    }

    private fun shippedConfig(): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream("config.yml")) { "Missing config.yml" }.use { it.readBytes() }

    private fun plugin(): JavaPlugin {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns dataFolder.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        every { plugin.getResource("config.yml") } answers { javaClass.classLoader.getResourceAsStream("config.yml") }
        return plugin
    }
}
