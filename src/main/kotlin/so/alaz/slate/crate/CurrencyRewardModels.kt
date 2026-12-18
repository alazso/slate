package so.alaz.slate.crate

import java.math.BigDecimal

sealed interface CrateCost {
    /**
     * A charge of [amount], in major units, through the Vault economy, made when the crate opens. [setting] is the
     * path of the amount in the crate file, such as `costs[0].amount`.
     */
    data class CurrencyCost(
        val amount: BigDecimal,
        val setting: String = "costs[0].amount",
    ) : CrateCost
}

sealed interface PrizeGrant {
    /**
     * A payment of [amount], in major units, through the Vault economy, made when the prize is delivered. [setting] is
     * as [CrateCost.CurrencyCost] has it.
     */
    data class CurrencyGrant(
        val amount: BigDecimal,
        val setting: String = "grants[0].amount",
    ) : PrizeGrant
}
