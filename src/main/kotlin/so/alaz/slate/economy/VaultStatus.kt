package so.alaz.slate.economy

import so.alaz.taffy.hooks.Detected
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.hooks.VaultWatch

/**
 * The state of the Vault economy Slate charges and pays through: the status of [latest], the latest lookup of the
 * [VaultWatch] Slate starts when it enables, which looks the economy up again when an economy registers or leaves.
 *
 * The watch is started with the `currency.vault.enabled` switch Slate enabled with, [switchedOnAtEnable]. When the
 * switch in the current config, [switchedOnInConfig], differs from it, the status keeps its state and its reason
 * gains [restartToSwitch], since the change takes effect only when Slate enables again.
 */
class VaultStatus(
    private val latest: () -> Detected<EconomyProvider>,
    private val switchedOnAtEnable: Boolean,
    private val switchedOnInConfig: () -> Boolean,
) {
    /** The status of the latest lookup. Reads nothing from the server, and may be called from any thread. */
    fun status(): HookStatus {
        val status = latest().status()
        if (switchedOnInConfig() == switchedOnAtEnable) return status
        val reason = listOfNotNull(status.reason(), restartToSwitch(!switchedOnAtEnable)).joinToString(" ")
        return HookStatus(status.plugin(), status.state(), status.version(), reason)
    }

    companion object {
        /**
         * The sentence added to the reason while `currency.vault.enabled` in the current config is [switchedOn] and
         * Slate enabled with the other value.
         */
        fun restartToSwitch(switchedOn: Boolean): String =
            "The currency.vault.enabled setting in config.yml was changed to $switchedOn after Slate enabled. Slate " +
                "keeps the value it enabled with, ${!switchedOn}, until the server restarts."
    }
}
