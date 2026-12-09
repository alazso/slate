package so.alaz.slate.crate

import so.alaz.slate.economy.CurrencyAmount

sealed interface CrateCost {
    data class CurrencyCost(
        val provider: String,
        val currency: String,
        val amount: CurrencyAmount,
    ) : CrateCost
}

sealed interface PrizeGrant {
    data class CurrencyGrant(
        val provider: String,
        val currency: String,
        val amount: CurrencyAmount,
    ) : PrizeGrant
}
