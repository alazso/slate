package so.alaz.slate.metrics

import io.mockk.every
import io.mockk.mockk
import java.io.InputStreamReader
import java.util.logging.Logger
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.taffy.platform.ErrorReports

class SlateMetricsTest {
    @Test
    fun `the FastStats token has the form FastStats accepts`() {
        assertTrue(Regex("[a-z0-9]{32}").matches(SlateMetrics.FASTSTATS_TOKEN))
    }

    @Test
    fun `the charts are built with ids FastStats accepts`() {
        val charts = SlateMetrics.charts({ emptyList() }, "sqlite") { 0L }

        assertEquals(SlateMetrics.CHART_IDS.size, charts.size)
    }

    @Test
    fun `templates in use are those of the crates whose animation is on, each once, sorted`() {
        val crates = listOf(
            crate(CrateAnimationConfig(enabled = true, template = "slot-machine")),
            crate(CrateAnimationConfig(enabled = true, template = "csgo")),
            crate(CrateAnimationConfig(enabled = true, template = "SLOT-MACHINE")),
            crate(CrateAnimationConfig(enabled = false, template = "agency-pick")),
            crate(null),
        )

        assertEquals(listOf("csgo", "slot-machine"), SlateMetrics.templatesInUse(crates))
    }

    @Test
    fun `a template that names no animation counts as the csgo animation it plays`() {
        val crates = listOf(crate(CrateAnimationConfig(enabled = true, template = "Steve's wheel")))

        assertEquals(listOf("csgo"), SlateMetrics.templatesInUse(crates))
    }

    @Test
    fun `no crate with its animation on gives an empty list`() {
        assertEquals(emptyList<String>(), SlateMetrics.templatesInUse(emptyList()))
    }

    @Test
    fun `the bundled config yml switches metrics on and names every collected value above the switch`() {
        val config = javaClass.classLoader.getResourceAsStream("config.yml")!!.use { stream ->
            YamlConfiguration.loadConfiguration(InputStreamReader(stream, Charsets.UTF_8))
        }
        val comment = config.getComments("metrics.enabled").joinToString("\n")

        assertEquals(true, config.get("metrics.enabled"))
        for (id in SlateMetrics.CHART_IDS + SlateMetrics.TAFFY_VERSION_CHART) {
            assertTrue(comment.contains("$id: "), id)
        }
        assertTrue(comment.contains("plugins/faststats/config.properties"), comment)
        assertTrue(comment.contains("No player names"), comment)
        assertFalse(comment.contains("bStats"), comment)
    }

    @Test
    fun `with the switch off nothing starts and the diagnostics say so`() {
        val owner = mockk<Plugin> { every { logger } returns Logger.getAnonymousLogger() }
        val metrics = SlateMetrics.builder(owner, ErrorReports(), false).start()

        assertFalse(metrics.bStatsStarted())
        assertNull(metrics.fastStatsSdk())
        assertEquals(
            listOf("metrics.enabled" to "false", "bStats" to "not running", "FastStats" to "not running", "FastStats error tracking" to "off"),
            StartedMetrics(false, metrics).diagnostics().map { it.label() to it.value() },
        )
        metrics.shutdown()
    }

    private fun crate(animation: CrateAnimationConfig?): CrateDefinition =
        mockk { every { this@mockk.animation } returns animation }
}
