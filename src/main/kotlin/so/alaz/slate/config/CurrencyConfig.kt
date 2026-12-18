package so.alaz.slate.config

/** The `currency` section of `config.yml`. */
data class CurrencyConfig(
    /** `currency.vault.enabled`: whether crate costs and currency prizes move money through the Vault economy. */
    val vaultEnabled: Boolean = true,
)
