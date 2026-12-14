package so.alaz.slate.config

import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.config.ConfigUpgrade

/**
 * The steps [ConfigLoader] runs on a `config.yml` older than the `config-version` of the shipped file, each under the
 * version it upgrades from.
 */
object ConfigFileUpgrades {
    val steps: ConfigUpgrade = ConfigUpgrade.none()
        .from(1) { keys ->
            removeRetiredKeys(keys)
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
