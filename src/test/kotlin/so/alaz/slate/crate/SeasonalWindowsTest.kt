package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.time.Instant
import java.util.Date
import java.util.logging.Logger
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.SlatePlugin
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig

/**
 * A seasonal window reads its `starts` and `ends` instants the same with and without quotes, and a date or a time with
 * no zone written without quotes as UTC.
 */
class SeasonalWindowsTest {
    private val tempDir = Files.createTempDirectory("slate-seasonal-windows-test")

    @AfterEach
    fun tearDown() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `YAML reads an instant without quotes as a date and one in quotes as text`() {
        val unquoted = YamlConfiguration().apply { loadFromString(crateYaml(quoted = false)) }
        val quoted = YamlConfiguration().apply { loadFromString(crateYaml(quoted = true)) }

        val starts = unquoted.getMapList("seasonal.windows").map { it["starts"] }
        val quotedStarts = quoted.getMapList("seasonal.windows").map { it["starts"] }

        assertTrue(starts.all { it is Date }, "starts is read as ${starts.map { it?.javaClass }}")
        assertTrue(quotedStarts.all { it is String }, "starts in quotes is read as ${quotedStarts.map { it?.javaClass }}")
    }

    @Test
    fun `a crate loads the same seasonal windows with and without quotes`() {
        val expected = listOf(
            SeasonalWindow(Instant.parse("2026-12-01T00:00:00Z"), Instant.parse("2027-01-06T00:00:00Z")),
            SeasonalWindow(Instant.parse("2027-06-01T12:30:00Z"), Instant.parse("2027-06-08T12:30:00Z")),
        )

        val unquoted = load("unquoted", crateYaml(quoted = false))
        val quoted = load("quoted", crateYaml(quoted = true))

        assertEquals(CrateState.SEASONAL, unquoted.lifecycle.state)
        assertEquals(expected, unquoted.lifecycle.seasonalWindows)
        assertEquals(expected, quoted.lifecycle.seasonalWindows)
    }

    @Test
    fun `the validator takes an instant with and without quotes`() {
        listOf(false, true).forEach { quoted ->
            val yaml = YamlConfiguration().apply { loadFromString(crateYaml(quoted)) }

            val result = ConfigValidator().validate(tempDir.resolve("alpha.yml").toFile(), yaml)

            assertEquals(emptyList<String>(), result.errors.map { "${it.keyPath}: ${it.message}" }, "quoted: $quoted")
        }
    }

    @Test
    fun `a value that is no instant gives none`() {
        assertNull(SeasonalWindow.instantOf(null))
        assertNull(SeasonalWindow.instantOf("December"))
        assertNull(SeasonalWindow.instantOf(20261201))
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), SeasonalWindow.instantOf(Date.from(Instant.parse("2026-12-01T00:00:00Z"))))
    }

    @Test
    fun `a date or a time with no zone without quotes is read as UTC and an offset names its zone`() {
        val yaml = YamlConfiguration().apply {
            loadFromString(
                """
                    |date: 2026-12-01
                    |time: 2026-12-01T18:30:00
                    |offset: 2026-12-01T18:30:00+02:00
                    |quoted-offset: "2026-12-01T18:30:00+02:00"
                    |quoted-time: "2026-12-01T18:30:00"
                    |quoted-date: "2026-12-01"
                    |
                """.trimMargin(),
            )
        }

        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), SeasonalWindow.instantOf(yaml.get("date")))
        assertEquals(Instant.parse("2026-12-01T18:30:00Z"), SeasonalWindow.instantOf(yaml.get("time")))
        assertEquals(Instant.parse("2026-12-01T16:30:00Z"), SeasonalWindow.instantOf(yaml.get("offset")))
        assertEquals(Instant.parse("2026-12-01T16:30:00Z"), SeasonalWindow.instantOf(yaml.get("quoted-offset")))
        assertNull(SeasonalWindow.instantOf(yaml.get("quoted-time")))
        assertNull(SeasonalWindow.instantOf(yaml.get("quoted-date")))
    }

    /** The crate of the crate file [text], loaded as `crates/[id].yml`. */
    private fun load(id: String, text: String): CrateDefinition {
        val crates = tempDir.resolve("crates")
        Files.createDirectories(crates)
        Files.writeString(crates.resolve("$id.yml"), text)
        val plugin = mockk<SlatePlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        val manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }
        manager.load()
        return requireNotNull(manager.byId(id)) { "the crate file does not load: $text" }
    }

    /** A seasonal crate file with two windows, their instants in quotes when [quoted] is true. */
    private fun crateYaml(quoted: Boolean): String {
        fun instant(text: String) = if (quoted) "\"$text\"" else text
        return """
            |config-version: 2
            |name: Alpha
            |state: seasonal
            |required-keys: 1
            |cooldown: 0s
            |key:
            |  material: TRIPWIRE_HOOK
            |seasonal:
            |  windows:
            |    - starts: ${instant("2026-12-01T00:00:00Z")}
            |      ends: ${instant("2027-01-06T00:00:00Z")}
            |    - {starts: ${instant("2027-06-01T12:30:00Z")}, ends: ${instant("2027-06-08T12:30:00Z")}}
            |prizes:
            |  p1:
            |    weight: 1
            |    items:
            |      - DIAMOND
            |
        """.trimMargin()
    }
}
