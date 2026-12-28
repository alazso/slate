package so.alaz.slate.metrics

import java.util.function.LongSupplier
import org.bukkit.plugin.Plugin
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.taffy.metrics.MetricChart
import so.alaz.taffy.metrics.Metrics
import so.alaz.taffy.metrics.MetricsBuilder
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.ErrorReports

/**
 * Slate's FastStats metrics through Taffy's [MetricsBuilder]: no bStats service id is set, so only FastStats starts,
 * with Taffy's usage chart `taffy_version` sent to Taffy's own FastStats project. The charts are those of [charts],
 * and their ids are listed in the comment above `metrics.enabled` in the bundled `config.yml`.
 */
object SlateMetrics {
    /** Slate's FastStats project token, a public client constant of the project at faststats.dev/project/slate. */
    const val FASTSTATS_TOKEN = "18fb13196a6049469d68981336303326"

    const val CRATE_COUNT = "crate_count"
    const val TEMPLATES_IN_USE = "templates_in_use"
    const val STORAGE_TYPE = "storage_type"
    const val OPENS = "opens"

    /** The ids of the charts Slate adds, in the order [charts] gives them. */
    val CHART_IDS: List<String> = listOf(CRATE_COUNT, TEMPLATES_IN_USE, STORAGE_TYPE, OPENS)

    /** The chart Taffy reports to its own FastStats project, from one plugin per server, with the Taffy version. */
    const val TAFFY_VERSION_CHART = "taffy_version"

    /** The animation templates a crate can play; any other `animation.template` plays [DEFAULT_TEMPLATE]. */
    private val TEMPLATES = CrateAnimationConfig.TEMPLATES.toSet()
    private val DEFAULT_TEMPLATE = CrateAnimationConfig.TEMPLATES.first()

    /** A builder for [owner] that reports to FastStats when [enabled], with no chart added yet. */
    fun builder(owner: Plugin, errors: ErrorReports, enabled: Boolean): MetricsBuilder =
        MetricsBuilder(owner, errors, enabled).fastStats(FASTSTATS_TOKEN)

    /**
     * Slate's charts. Each supplier reads in-memory state only: [crates] gives the loaded crates, [storageType] is the
     * id of the database Slate started on, and [opens] gives the running total of completed crate openings.
     */
    fun charts(
        crates: () -> Collection<CrateDefinition>,
        storageType: String,
        opens: LongSupplier,
    ): List<MetricChart> = listOf(
        MetricChart.number(CRATE_COUNT) { crates().size },
        MetricChart.stringList(TEMPLATES_IN_USE) { templatesInUse(crates()) },
        MetricChart.string(STORAGE_TYPE) { storageType },
        MetricChart.counter(OPENS, opens),
    )

    /**
     * The animation templates the crates whose animation is on play, each once, sorted. An `animation.template` that
     * names no template counts as [DEFAULT_TEMPLATE], which is what such a crate plays.
     */
    fun templatesInUse(crates: Collection<CrateDefinition>): List<String> =
        crates.mapNotNull { crate -> crate.animation?.takeIf { it.enabled }?.template?.lowercase() }
            .map { if (it in TEMPLATES) it else DEFAULT_TEMPLATE }
            .distinct()
            .sorted()
}

/** The [metrics] Slate started at enable, with the `metrics.enabled` it read then as [switchedOn]. */
class StartedMetrics(val switchedOn: Boolean, val metrics: Metrics) {
    /** A `metrics.enabled` line followed by the lines of [Metrics.diagnostics]. Never blocks; safe on any thread. */
    fun diagnostics(): List<DiagnosticReport.Line> =
        listOf(DiagnosticReport.Line("metrics.enabled", switchedOn.toString())) + metrics.diagnostics()
}
