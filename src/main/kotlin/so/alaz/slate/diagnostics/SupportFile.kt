package so.alaz.slate.diagnostics

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.function.Supplier
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import org.bukkit.plugin.Plugin
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.scheduler.ServerPlatform
import so.alaz.taffy.platform.DiagnosticFile
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.DiagnosticReport.Line
import so.alaz.taffy.platform.RecentLog
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * What the support file reads of the running Slate. Each function reads in-memory state only, never blocks, and may
 * throw: its section then holds one `could not be read` line.
 *
 * @property storage the lines of `TaffyStorage.diagnostics`
 * @property integrations one `HookStatus.line` per integration, which can quote an exception another plugin threw
 * @property metrics the lines of `StartedMetrics.diagnostics`, or null before the metrics start
 * @property crateCount the number of loaded crates
 * @property restartPending the `config.yml` keys of `ConfigManager.restartPending`, which wait for a restart
 */
class SupportSources(
    val storage: () -> List<Line>,
    val integrations: () -> List<String>,
    val metrics: () -> List<Line>?,
    val crateCount: () -> Int,
    val restartPending: () -> List<String>,
)

/**
 * The support file `/slate debug dump` writes: a Taffy [DiagnosticReport] written through [DiagnosticFile] to
 * `diagnostics` in Slate's data folder, which keeps the newest [DiagnosticFile.KEPT_FILES] files.
 *
 * The report holds Taffy's `Server` section, then the sections [PLATFORM] (the platform Slate detected, Purpur
 * included, and the server's full version), [PLUGINS] (each installed plugin with its version), [STORAGE], [SETTINGS]
 * (the `config.yml` keys that changed since startup and wait for a restart, or `none`), [INTEGRATIONS], [METRICS] and
 * [CRATES] (the loaded crate count). [DiagnosticReport] cuts a section after
 * [DiagnosticReport.MAX_LINES] lines with a line that counts the rest. The file adds `config.yml`, every crate file and
 * every locale file, each with its secrets hidden by `Redaction.hide`, and the entries of the [RecentLog] Slate
 * attached at enable.
 */
object SupportFile {
    const val PLATFORM = "Platform"
    const val PLUGINS = "Plugins"
    const val STORAGE = "Storage"
    const val SETTINGS = "Settings"
    const val INTEGRATIONS = "Integrations"
    const val METRICS = "Metrics"
    const val CRATES = "Crates"

    private const val CONFIG_FILE = "config.yml"
    private const val CRATES_FOLDER = "crates"
    private const val YAML_SUFFIX = ".yml"

    /**
     * Builds the report on the calling thread, which must be one that may read [plugin]'s server and every function
     * of [sources], such as the thread of the command that asks for the file.
     */
    fun report(plugin: Plugin, mode: Scheduler.Mode, sources: SupportSources): DiagnosticReport =
        DiagnosticReport.builder(plugin, mode)
            .section(PLATFORM, Supplier { platform(plugin, mode) })
            .section(PLUGINS, Supplier { plugins(plugin) })
            .section(STORAGE, Supplier { sources.storage() })
            .section(SETTINGS, Supplier { settings(sources.restartPending()) })
            .section(INTEGRATIONS, Supplier { sources.integrations().map { Line.redacted("", it) } })
            .section(METRICS, Supplier { sources.metrics() ?: listOf(Line("State", "not started")) })
            .section(CRATES, Supplier { listOf(Line("Loaded", sources.crateCount().toString())) })
            .build()

    /**
     * Writes [report] with the files of [files] and the entries of [log] on an async thread of [scheduler]: the
     * folders are listed and the files read there. The future completes on that thread with the absolute path of the
     * file, or exceptionally with what stopped the write.
     */
    fun write(
        plugin: Plugin,
        scheduler: Scheduler,
        report: DiagnosticReport,
        log: RecentLog?,
        recursiveCrates: Boolean,
    ): CompletableFuture<Path> =
        scheduler.dispatch(ThreadTag.ASYNC, Supplier { files(plugin.dataFolder.toPath(), recursiveCrates) })
            .thenCompose { files ->
                val builder = DiagnosticFile.builder(plugin, report).config(files)
                if (log != null) builder.log(log)
                builder.write(scheduler)
            }

    /**
     * `config.yml` of [dataFolder], then the `.yml` files of its crates folder, those of its subfolders too when
     * [recursiveCrates] holds, then the `.yml` files of its locales folder, each folder's files sorted by their path
     * inside it. A file or subfolder whose name starts with a dot is left out, as the crate loader leaves it out, and
     * a subfolder reached through a symbolic link is not entered. A missing folder adds no file. Reads the file
     * system, so call off the server threads.
     */
    fun files(dataFolder: Path, recursiveCrates: Boolean): List<Path> =
        listOf(dataFolder.resolve(CONFIG_FILE)) +
            yamlFiles(dataFolder.resolve(CRATES_FOLDER), recursiveCrates) +
            yamlFiles(dataFolder.resolve(SlateMessages.FOLDER), recursive = false)

    private fun yamlFiles(folder: Path, recursive: Boolean): List<Path> {
        if (!folder.isDirectory()) return emptyList()
        val files = mutableListOf<Path>()
        collectYaml(folder, recursive, files)
        return files.sortedBy { folder.relativize(it).joinToString("/") }
    }

    private fun collectYaml(folder: Path, recursive: Boolean, into: MutableList<Path>) {
        val entries = Files.list(folder).use { it.toList() }
        for (entry in entries) {
            when {
                entry.name.startsWith(".") -> Unit
                Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) -> if (recursive) collectYaml(entry, true, into)
                entry.isRegularFile() && entry.name.endsWith(YAML_SUFFIX, ignoreCase = true) -> into.add(entry)
            }
        }
    }

    private fun settings(restartPending: List<String>): List<Line> = listOf(Line.pendingRestart(restartPending))

    private fun platform(plugin: Plugin, mode: Scheduler.Mode): List<Line> = listOf(
        Line("Platform", ServerPlatform.of(mode).displayName()),
        Line("Server build", plugin.server.version),
    )

    private fun plugins(plugin: Plugin): List<Line> =
        plugin.server.pluginManager.plugins
            .sortedBy { it.name.lowercase() }
            .map { installed ->
                val state = if (installed.isEnabled) "" else " (disabled)"
                Line(installed.name, installed.pluginMeta.version + state)
            }

    private fun ServerPlatform.displayName(): String = name.lowercase().replaceFirstChar(Char::uppercase)
}
