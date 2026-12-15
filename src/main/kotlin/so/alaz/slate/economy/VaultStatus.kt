package so.alaz.slate.economy

import so.alaz.taffy.hooks.Detected
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.hooks.VaultOptions

/**
 * The state of the Vault economy, read through Taffy's [EconomyProvider.vault]. A lookup reads the Vault plugin and the
 * economy registration and calls nothing in the economy. Slate pays through
 * [so.alaz.slate.economy.provider.VaultEconomyProvider], never through the provider a lookup finds.
 *
 * Slate picks its payment provider once, when it enables, so every lookup uses the Vault switch Slate enabled with,
 * [switchedOnAtEnable], and [options] builds the options for that switch. When the switch in the current config,
 * [switchedOnInConfig], differs from it, the status keeps its state and its reason gains [restartToSwitch], since
 * the change takes effect only when Slate enables again.
 *
 * [paysThroughVault] tells whether the provider Slate pays through is the Vault one. A lookup that finds an economy
 * while Slate does not pay through Vault, such as one registered after Slate enabled, reads [HookState.FAILED] with
 * [NOT_IN_USE] as its reason, so the status never reads on while Slate cannot charge or pay through Vault.
 */
class VaultStatus(
    private val options: (switchedOn: Boolean) -> VaultOptions,
    private val switchedOnAtEnable: Boolean,
    private val switchedOnInConfig: () -> Boolean,
    private val paysThroughVault: () -> Boolean,
) {
    private var previous: Detected<EconomyProvider>? = null

    /**
     * Looks the economy up again and gives its status. A lookup whose status equals the one before it is neither
     * warned about nor reported, so a Vault that stays broken is warned about once. May be called from any thread.
     */
    @Synchronized
    fun lookUp(): HookStatus {
        val result = EconomyProvider.vault(options(switchedOnAtEnable), previous)
        previous = result
        val found = result.status()
        val status = if (found.state() != HookState.ON || paysThroughVault()) {
            found
        } else {
            HookStatus(found.plugin(), HookState.FAILED, found.version(), NOT_IN_USE)
        }
        if (switchedOnInConfig() == switchedOnAtEnable) return status
        val reason = listOfNotNull(status.reason(), restartToSwitch(!switchedOnAtEnable)).joinToString(" ")
        return HookStatus(status.plugin(), status.state(), status.version(), reason)
    }

    companion object {
        /** The reason given while an economy is registered with Vault but Slate does not pay through it. */
        const val NOT_IN_USE = "An economy is registered with Vault, but none was registered when Slate enabled, so " +
            "paid opens and currency prizes do not go through Vault. Slate uses it once it enables again with the " +
            "economy already registered: restart the server, and check that the economy plugin enables before Slate."

        /**
         * The sentence added to the reason while `currency.vault.enabled` in the current config is [switchedOn] and
         * Slate enabled with the other value.
         */
        fun restartToSwitch(switchedOn: Boolean): String =
            "The currency.vault.enabled setting in config.yml was changed to $switchedOn after Slate enabled. Slate " +
                "keeps the value it enabled with, ${!switchedOn}, until the server restarts."
    }
}
