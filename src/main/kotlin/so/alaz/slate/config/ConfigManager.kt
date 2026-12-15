package so.alaz.slate.config

import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.ConfigLoadException
import so.alaz.taffy.config.ConfigLoader

class ConfigManager(
    private val plugin: JavaPlugin,
    private val validator: ConfigValidator = ConfigValidator(),
) {
    private val configRef = AtomicReference(PluginConfig())
    val current: PluginConfig get() = configRef.get()

    /**
     * Loads `config.yml` through Taffy's [ConfigLoader]: a missing file is written from the jar, an older file is
     * upgraded through [ConfigFileUpgrades] and gains every shipped key it lacks, with the previous file kept as
     * `config.yml.v<N>.bak`, and a file newer than the shipped `config-version` is refused and left as it is. The
     * settings in effect change only when the file loads and validates; otherwise the result holds the errors.
     *
     * An upgrade step that throws is also logged with its stack trace and reported under `config`.
     */
    @Synchronized
    fun load(): ValidationResult {
        val file = File(plugin.dataFolder, ConfigLoader.FILE_NAME)
        val yaml = try {
            ConfigLoader(plugin.dataFolder.toPath(), { plugin.getResource(ConfigLoader.FILE_NAME) }, plugin.logger)
                .upgrades(ConfigFileUpgrades.steps)
                .refuseNewer()
                .load()
        } catch (failure: ConfigLoadException) {
            val stepFailure = failure.cause as? RuntimeException
            if (stepFailure != null) {
                LogUtil.error("config", "Failed to upgrade ${file.path}", stepFailure)
            }
            return ValidationResult(listOf(ValidationError(file.path, "", failure.message.orEmpty())), emptyList())
        }
        val result = validator.validate(file, yaml)
        if (result.isValid) {
            configRef.set(parsePluginConfig(yaml))
        }
        return result
    }

    fun reload(): ValidationResult = load()

    private fun parsePluginConfig(yaml: YamlConfiguration): PluginConfig {
        return PluginConfig(
            configVersion = yaml.getInt("config-version", 1),
            debug = yaml.getBoolean("debug", false),
            language = yaml.getString("language", "en").orEmpty(),
            broadcastPrefix = yaml.getString("broadcastPrefix", "<gold>[Slate]</gold> ").orEmpty(),
            addMissingLocaleKeys = yaml.getBoolean("locales.add-missing-keys", true),
            formatPlaceholderOutput = yaml.getBoolean("placeholders.formatted-output", false),
            crateScanRecursive = yaml.getBoolean("crateScanRecursive", false),
            maxBulkOpenAmount = yaml.getInt("maxBulkOpenAmount", 10),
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
            poolSize = yaml.getInt("database.poolSize", 10),
            connectionTimeout = yaml.getLong("database.connectionTimeoutMs", 30_000L).milliseconds,
            asyncThreads = yaml.getInt("database.async-threads", 2),
        )
    }

    private fun parseCurrencyConfig(yaml: YamlConfiguration): CurrencyConfig {
        return CurrencyConfig(
            defaultProvider = yaml.getString("currency.default-provider", "auto").orEmpty(),
            defaultCurrency = yaml.getString("currency.default-currency", "money").orEmpty(),
            vaultEnabled = yaml.getBoolean("currency.vault.enabled", true),
            vaultCurrencyId = yaml.getString("currency.vault.currency-id", "money").orEmpty(),
            vaultCurrencyName = yaml.getString("currency.vault.currency-name", "Money").orEmpty(),
            vaultCurrencySymbol = yaml.getString("currency.vault.currency-symbol"),
            vaultDecimals = yaml.getInt("currency.vault.decimals", 2),
            format = CurrencyFormatConfig(
                standard = yaml.getString("currency.format.standard", "us").orEmpty(),
                symbolPlacement = yaml.getString("currency.format.symbol-placement", "prefix").orEmpty(),
                useGrouping = yaml.getBoolean("currency.format.use-grouping", true),
                minFractionDigits = yaml.getInt("currency.format.min-fraction-digits", 2),
                maxFractionDigits = yaml.getInt("currency.format.max-fraction-digits", 2),
                defaultSymbol = yaml.getString("currency.format.default-symbol", "$").orEmpty(),
                customPattern = yaml.getString("currency.format.custom.pattern"),
                customDecimalSeparator = yaml.getString("currency.format.custom.decimal-separator", ".").orEmpty(),
                customGroupingSeparator = yaml.getString("currency.format.custom.grouping-separator", ",").orEmpty(),
            ),
        )
    }
}
