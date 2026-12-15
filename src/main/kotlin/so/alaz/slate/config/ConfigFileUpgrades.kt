package so.alaz.slate.config

import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.config.ConfigUpgrade

/**
 * The steps [ConfigLoader] runs on a `config.yml` older than the `config-version` of the shipped file, each under the
 * version it upgrades from.
 */
object ConfigFileUpgrades {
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
            replaceShippedComment(
                keys,
                "currency.default-provider",
                previous = listOf("auto = Ledger first, then Vault, then NoOp."),
                current = listOf(
                    "auto or vault, both with the same result: Slate uses Vault when vault.enabled is true and an",
                    "economy plugin is registered with Vault, and no economy otherwise.",
                ),
            )
            replaceShippedComment(
                keys,
                "currency.default-currency",
                previous = listOf("Used when callers do not specify a currency."),
                current = listOf("Used when callers do not specify a currency. Vault serves only vault.currency-id."),
            )
        }

    /**
     * Removes the Redis cluster section and the Ledger economy switch, which no setting reads, and the `cluster`
     * section when it holds nothing else.
     */
    private fun removeRetiredKeys(keys: ConfigUpgrade.Keys) {
        keys.remove("cluster.redis")
        if (keys.yaml().getConfigurationSection("cluster")?.getKeys(false)?.isEmpty() == true) {
            keys.remove("cluster")
        }
        keys.remove("currency.ledger")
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

    /**
     * Sets the comment lines above [path] to [current] when they are exactly [previous], the lines the earlier version
     * shipped, so a comment the owner wrote stays.
     */
    private fun replaceShippedComment(
        keys: ConfigUpgrade.Keys,
        path: String,
        previous: List<String>,
        current: List<String>,
    ) {
        val yaml = keys.yaml()
        if (yaml.getComments(path) == previous) {
            yaml.setComments(path, current)
        }
    }
}
