package so.alaz.slate.config

import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.config.ConfigUpgrade

/**
 * The steps [ConfigLoader] runs on a `config.yml` older than the `config-version` of the shipped file, each under the
 * version it upgrades from.
 */
object ConfigFileUpgrades {
    /** The `config-version` from which `config.yml` holds no Vault currency key but `currency.vault.enabled`. */
    const val WITHOUT_VAULT_CURRENCY_KEYS = 2

    /**
     * The currency keys no setting reads from [WITHOUT_VAULT_CURRENCY_KEYS] on: Vault names its own currency and
     * formats its own amounts.
     */
    private val RETIRED_CURRENCY_KEYS = listOf(
        "currency.default-provider",
        "currency.default-currency",
        "currency.vault.currency-id",
        "currency.vault.currency-name",
        "currency.vault.currency-symbol",
        "currency.vault.decimals",
        "currency.format",
    )

    private const val VAULT_ENABLED = "currency.vault.enabled"

    /** The comment the shipped file has above [VAULT_ENABLED]. */
    private val VAULT_ENABLED_COMMENT = listOf(
        "Whether crate costs and currency prizes move money through the economy plugin registered",
        "with Vault, such as EssentialsX. Amounts in crate files are written in that economy's money,",
        "such as 12.50, and shown as the economy formats them. Slate reads this when the server starts.",
    )

    private const val ASYNC_THREADS = "database.async-threads"

    /** The `database.async-threads` of the shipped file. */
    private const val SHIPPED_ASYNC_THREADS = 2

    /** The comment the shipped file has above `database.async-threads`. */
    private val ASYNC_THREADS_COMMENT =
        listOf("The threads that run database work, 1 to poolSize. Each holds one connection while it runs.")

    val steps: ConfigUpgrade = ConfigUpgrade.none()
        .from(1) { keys ->
            removeRetiredKeys(keys)
            keepThreadsWithinPool(keys)
            explainVaultSwitch(keys)
        }

    /**
     * Removes the Redis cluster section, the Ledger economy switch and the [RETIRED_CURRENCY_KEYS], which no setting
     * reads, and the `cluster` section when it holds nothing else.
     */
    private fun removeRetiredKeys(keys: ConfigUpgrade.Keys) {
        keys.remove("cluster.redis")
        if (keys.yaml().getConfigurationSection("cluster")?.getKeys(false)?.isEmpty() == true) {
            keys.remove("cluster")
        }
        keys.remove("currency.ledger")
        RETIRED_CURRENCY_KEYS.forEach(keys::remove)
    }

    /**
     * Sets `database.async-threads`, with the comment the shipped file has above it, to `database.poolSize` when the
     * file has no such key and its pool holds fewer connections than the [SHIPPED_ASYNC_THREADS] the key would be
     * added with, since more threads than connections fail validation.
     */
    private fun keepThreadsWithinPool(keys: ConfigUpgrade.Keys) {
        val yaml = keys.yaml()
        val poolSize = yaml.getInt("database.poolSize")
        if (!yaml.contains(ASYNC_THREADS, true) && poolSize in 1 until SHIPPED_ASYNC_THREADS) {
            yaml.set(ASYNC_THREADS, poolSize)
            yaml.setComments(ASYNC_THREADS, ASYNC_THREADS_COMMENT)
        }
    }

    /** Sets the comment the shipped file has above [VAULT_ENABLED] when the file has the key with no comment above it. */
    private fun explainVaultSwitch(keys: ConfigUpgrade.Keys) {
        val yaml = keys.yaml()
        if (yaml.contains(VAULT_ENABLED, true) && yaml.getComments(VAULT_ENABLED).isEmpty()) {
            yaml.setComments(VAULT_ENABLED, VAULT_ENABLED_COMMENT)
        }
    }
}
