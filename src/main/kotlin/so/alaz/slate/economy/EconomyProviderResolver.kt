package so.alaz.slate.economy

import org.bukkit.Server
import so.alaz.slate.config.CurrencyConfig
import so.alaz.slate.economy.provider.NoOpEconomyProvider
import so.alaz.slate.economy.provider.VaultEconomyProvider

class EconomyProviderResolver(
    private val server: Server,
    private val config: CurrencyConfig,
) {
    fun resolve(): EconomyProvider {
        val vault = buildVaultProvider()
        if (vault != null && vault.isAvailable()) {
            return vault
        }
        return NoOpEconomyProvider()
    }

    private fun buildVaultProvider(): EconomyProvider? {
        if (!config.vaultEnabled) return null
        val plugin = server.pluginManager.getPlugin("Vault")
        if (plugin == null || !plugin.isEnabled) return null
        return VaultEconomyProvider(
            server = server,
            currencyId = config.vaultCurrencyId,
            currencyName = config.vaultCurrencyName,
            currencySymbol = config.vaultCurrencySymbol,
            decimals = config.vaultDecimals,
        )
    }
}

