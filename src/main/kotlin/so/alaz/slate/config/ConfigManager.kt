package so.alaz.slate.config

import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.ConfigHolder
import so.alaz.taffy.config.ConfigLoadException
import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.config.RestartKeys

/**
 * The outcome of [ConfigManager.reload].
 *
 * @property validation the errors the reload found in `config.yml`, or the one error that stopped the file loading
 * @property failure the line Taffy's [ConfigHolder] gives for a reload that failed, which names the error and says
 *     that the settings in effect stay, or null when the reloaded settings are in effect
 * @property restartPending the keys [ConfigManager.restartPending] names after the reload
 */
data class ConfigReloadResult(
    val validation: ValidationResult,
    val failure: String?,
    val restartPending: List<String>,
) {
    val applied: Boolean get() = failure == null
}

/**
 * Holds the settings of `config.yml` in Taffy's [ConfigHolder]. [load] reads them at startup, and [reload] puts the
 * settings of the file in effect only when it loads and validates, so a broken file keeps the settings in effect.
 *
 * The `database` keys take effect only when the server restarts: [startup] holds the settings storage started with,
 * and [restartPending] names the `database` keys whose value changed since. Debug mode is held in [debug], outside the
 * settings.
 *
 * Thread-safe: [current], [startup], [debug] and [restartPending] may be read from any thread. [load] and [reload]
 * read the file on the calling thread and never overlap.
 */
class ConfigManager(
    private val plugin: JavaPlugin,
    private val validator: ConfigValidator = ConfigValidator(),
) {
    /** The settings of one load, the `debug` value it read and the file as it was read, for [RestartKeys]. */
    private class Loaded(val settings: PluginConfig, val debug: Boolean, val yaml: YamlConfiguration)

    @Volatile
    private var holder: ConfigHolder<Loaded>? = null

    /** What the last run of [read] found. Written and read only while [load] or [reload] holds the lock. */
    private var validation = VALID

    /** The line [ConfigHolder] gave for the running [reload]. Written and read only while [reload] holds the lock. */
    private var failure: String? = null

    /** Whether debug mode is on. A [reload] changes it only when the file's `debug` value changed. */
    val debug = DebugSwitch()

    /** The settings in effect: those of the last [load] or [reload] that succeeded, or the defaults before a [load] has. */
    val current: PluginConfig get() = holder?.get()?.settings ?: DEFAULTS

    /**
     * The settings of the last [load] that succeeded, which a [reload] never changes, or the defaults before a [load]
     * has. Settings that take effect only after a restart, such as `database`, are read from here.
     */
    val startup: PluginConfig get() = holder?.startup()?.settings ?: DEFAULTS

    /**
     * Loads `config.yml` through Taffy's [ConfigLoader]: a missing file is written from the jar, an older file is
     * upgraded through [ConfigFileUpgrades] and gains every shipped key it lacks, with the previous file kept as
     * `config.yml.v<N>.bak`, and a file newer than the shipped `config-version` is refused and left as it is. When the
     * file loads and validates, its settings become both [current] and [startup] and [debug] is set to its `debug`
     * value; otherwise nothing changes and the result holds the errors.
     *
     * A setting the file still has under an old name, which [ConfigFileUpgrades.readOldNames] lists, is read under its
     * new name, and a warning that names both is logged and added to the warnings of the result. The file is not
     * changed. An upgrade step that throws is also logged with its stack trace and reported under `config`.
     */
    @Synchronized
    fun load(): ValidationResult {
        val loaded = try {
            ConfigHolder.load(ConfigHolder.Loader { read() }) { line -> failure = line }
        } catch (failed: ConfigLoadException) {
            return validation
        }
        holder = loaded
        debug.set(loaded.get().debug)
        return validation
    }

    /**
     * Reads `config.yml` again as [load] does, through [ConfigHolder.reload]. When the file loads and validates, its
     * settings become [current], and [debug] is set to its `debug` value when that differs from the value the settings
     * it replaces were read with. Otherwise the settings in effect stay and the result holds the failure line.
     *
     * @throws IllegalStateException when no [load] has succeeded
     */
    @Synchronized
    fun reload(): ConfigReloadResult {
        val loaded = checkNotNull(holder) { "config.yml has not loaded" }
        val before = loaded.get()
        failure = null
        if (loaded.reload()) {
            val after = loaded.get()
            if (after.debug != before.debug) debug.set(after.debug)
        }
        return ConfigReloadResult(validation, failure, restartPending())
    }

    /**
     * The `database` keys whose value in the settings in effect differs from the one [startup] was read with, sorted,
     * through [RestartKeys.changed]. They take effect when the server restarts. Empty before a [load] has succeeded.
     */
    fun restartPending(): List<String> {
        val loaded = holder ?: return emptyList()
        return RestartKeys.changed(loaded.startup().yaml, loaded.get().yaml) { path -> takesEffectOnRestart(path) }
    }

    /** Reads and validates `config.yml`, for [ConfigHolder]. Call while [load] or [reload] holds the lock. */
    private fun read(): Loaded {
        val file = File(plugin.dataFolder, ConfigLoader.FILE_NAME)
        val notes = mutableListOf<String>()
        val yaml = try {
            ConfigLoader(plugin.dataFolder.toPath(), { plugin.getResource(ConfigLoader.FILE_NAME) }, plugin.logger)
                .upgrades(ConfigFileUpgrades.steps(notes::add))
                .refuseNewer()
                .load()
        } catch (failure: ConfigLoadException) {
            val stepFailure = failure.cause as? RuntimeException
            if (stepFailure != null) {
                LogUtil.error("config", "Failed to upgrade ${file.path}", stepFailure)
            }
            validation = ValidationResult(listOf(ValidationError(file.path, "", failure.message.orEmpty())), emptyList())
            throw failure
        }
        notes.forEach { LogUtil.warn("${file.path}: $it") }
        val oldNames = ConfigFileUpgrades.readOldNames(yaml).map { ValidationWarning(file.path, it.old, it.describe()) }
        oldNames.forEach(LogUtil::validationWarning)
        val validated = validator.validate(file, yaml)
        val result = validated.copy(warnings = oldNames + validated.warnings)
        validation = result
        if (!result.isValid) throw ConfigLoadException(describe(file, result.errors))
        return Loaded(parsePluginConfig(yaml), yaml.getBoolean("debug", false), yaml)
    }

    /**
     * The failure message of a file with [errors], such as `config.yml has 2 errors: max-bulk-open-amount must be >= 1;
     * gui.menu.border-material: invalid material`. Past [SHOWN_ERRORS] errors it counts the rest, which the console
     * lists.
     */
    private fun describe(file: File, errors: List<ValidationError>): String {
        val count = if (errors.size == 1) "an error" else "${errors.size} errors"
        val shown = errors.take(SHOWN_ERRORS).joinToString("; ") { error ->
            val key = error.keyPath
            if (key.isBlank() || error.message.startsWith(key)) error.message else "$key: ${error.message}"
        }
        val more = errors.size - SHOWN_ERRORS
        val rest = if (more > 0) "; and $more more, which the console lists" else ""
        return "${file.name} has $count: $shown$rest"
    }

    private fun parsePluginConfig(yaml: YamlConfiguration): PluginConfig {
        return PluginConfig(
            configVersion = yaml.getInt("config-version", 1),
            language = yaml.getString("language", "en").orEmpty(),
            broadcastPrefix = yaml.getString("broadcast-prefix", "<gold>[Slate]</gold> ").orEmpty(),
            addMissingLocaleKeys = yaml.getBoolean("locales.add-missing-keys", true),
            formatPlaceholderOutput = yaml.getBoolean("placeholders.formatted-output", false),
            crateScanRecursive = yaml.getBoolean("crate-scan-recursive", false),
            maxBulkOpenAmount = yaml.getInt("max-bulk-open-amount", 10),
            gui = GuiConfig(
                clickCooldownMs = yaml.getLong("gui.click-cooldown-ms", 100L),
                animationTimeoutSeconds = yaml.getLong("gui.animation-timeout-seconds", 30L),
                animationCloseSafeguard = AnimationCloseSafeguard.parse(
                    yaml.getString("gui.animation-close-safeguard"),
                ) ?: AnimationCloseSafeguard.COMPLETE_ON_CLOSE,
                closeOnDamage = yaml.getBoolean("gui.close-on-damage", true),
                menu = MenuGuiConfig(
                    rows = yaml.getInt("gui.menu.rows", 4),
                    borderMaterial = yaml.getString("gui.menu.border-material", "GRAY_STAINED_GLASS_PANE").orEmpty(),
                    crateSlots = SlotRangeParser.parse(yaml.getString("gui.menu.crate-slots"))
                        .ifEmpty { MenuGuiConfig().crateSlots },
                ),
            ),
            anchors = AnchorProtectionConfig(
                breakConfirmEnabled = yaml.getBoolean("anchors.break-confirmation.enabled", false),
                breakConfirmWindowSeconds = yaml.getLong("anchors.break-confirmation.window-seconds", 5L).coerceAtLeast(1L),
            ),
            database = parseDatabaseConfig(yaml),
            currency = parseCurrencyConfig(yaml),
            keys = KeysConfig(
                inventoryFull = InventoryFull.parse(yaml.getString("keys.inventory-full")) ?: InventoryFull.DROP,
            ),
            backups = BackupsConfig(
                crateVersions = yaml.getInt("backups.crate-versions", BackupsConfig.DEFAULT_CRATE_VERSIONS),
                automaticCopies = yaml.getInt("backups.automatic-copies", BackupsConfig.DEFAULT_AUTOMATIC_COPIES),
            ),
            metricsEnabled = yaml.getBoolean("metrics.enabled", true),
        )
    }

    /**
     * The `database` section of a file [ConfigValidator] accepted. An `ssl-mode` it did not check, which only a
     * SQLite config can hold, gives [DatabaseSslMode.PREFER].
     */
    private fun parseDatabaseConfig(yaml: YamlConfiguration): DatabaseConfig {
        val type = yaml.getString("database.type", DatabaseType.SQLITE.id).orEmpty()
        return DatabaseConfig(
            type = checkNotNull(DatabaseType.parse(type)) { "database.type \"$type\" names no database type" },
            host = yaml.getString("database.host", "localhost").orEmpty(),
            port = yaml.getInt("database.port", 0),
            name = yaml.getString("database.name", "slate").orEmpty(),
            user = yaml.getString("database.user", "slate").orEmpty(),
            password = yaml.getString("database.password", "").orEmpty(),
            sslMode = DatabaseSslMode.parse(yaml.getString("database.ssl-mode", "").orEmpty()) ?: DatabaseSslMode.PREFER,
            poolSize = yaml.getInt("database.pool-size", 10),
            connectionTimeout = yaml.getLong("database.connection-timeout-ms", 30_000L).milliseconds,
            asyncThreads = yaml.getInt("database.async-threads", 2),
        )
    }

    private fun parseCurrencyConfig(yaml: YamlConfiguration): CurrencyConfig =
        CurrencyConfig(vaultEnabled = yaml.getBoolean("currency.vault.enabled", true))

    private companion object {
        val DEFAULTS = PluginConfig()
        val VALID = ValidationResult(emptyList(), emptyList())

        /** The section whose keys take effect only when the server restarts. */
        const val RESTART_SECTION = "database"

        /** The most errors the failure message of a reload names one by one. */
        const val SHOWN_ERRORS = 3

        fun takesEffectOnRestart(path: String): Boolean =
            path == RESTART_SECTION || path.startsWith("$RESTART_SECTION.")
    }
}
