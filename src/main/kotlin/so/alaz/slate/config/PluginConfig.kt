package so.alaz.slate.config

/**
 * The settings of `config.yml`, as [ConfigManager] holds them. Debug mode is not among them: it is the
 * [ConfigManager.debug] switch.
 */
data class PluginConfig(
    val configVersion: Int = 1,
    val language: String = "en",
    val broadcastPrefix: String = "<gold>[Slate]</gold> ",
    /** Whether Slate appends to `locales/en.yml`, when it enables, every bundled message key the file lacks. */
    val addMissingLocaleKeys: Boolean = true,
    /**
     * Whether the color, decoration, gradient, rainbow and reset tags in PlaceholderAPI output are read in hologram
     * lines and menu titles.
     */
    val formatPlaceholderOutput: Boolean = false,
    val crateScanRecursive: Boolean = false,
    val maxBulkOpenAmount: Int = 10,
    val gui: GuiConfig = GuiConfig(),
    val anchors: AnchorProtectionConfig = AnchorProtectionConfig(),
    val database: DatabaseConfig = DatabaseConfig(),
    val currency: CurrencyConfig = CurrencyConfig(),
    val keys: KeysConfig = KeysConfig(),
    val backups: BackupsConfig = BackupsConfig(),
    /** Whether Slate starts its FastStats metrics when it enables: `metrics.enabled`. */
    val metricsEnabled: Boolean = true,
)
