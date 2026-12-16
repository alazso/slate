package so.alaz.slate.economy

import java.math.BigDecimal
import java.math.RoundingMode
import so.alaz.taffy.hooks.EconomyProvider

/**
 * The money of crate files: the `amount` of a currency cost or grant, written in major units such as `12.50`, and the
 * `provider` that names the economy it moves through.
 */
object MoneyAmounts {
    /** The decimal places an amount is checked at: the most [EconomyProvider.MAX_SCALE] lets reach an economy. */
    const val CHECK_SCALE = EconomyProvider.MAX_SCALE

    /** The provider names, besides no provider, that name the Vault economy. */
    private val VAULT_NAMES = setOf("vault", "default")

    /**
     * [raw] as an amount: a YAML number, or text holding a decimal number such as `12.50`. Null for any other value,
     * a number that is not finite included.
     */
    fun parse(raw: Any?): BigDecimal? = when (raw) {
        null -> null
        is BigDecimal -> raw
        is Double -> raw.takeIf { it.isFinite() }?.let { BigDecimal(it.toString()) }
        is Float -> raw.takeIf { it.isFinite() }?.let { BigDecimal(it.toString()) }
        is Number -> raw.toString().toBigDecimalOrNull()
        is String -> raw.trim().toBigDecimalOrNull()
        else -> null
    }

    /** Whether [amount] is above zero once rounded half-even to [CHECK_SCALE] decimal places. */
    fun isPositive(amount: BigDecimal): Boolean = amount.setScale(CHECK_SCALE, RoundingMode.HALF_EVEN).signum() > 0

    /** Whether [provider], the `provider` of a cost or grant, names the Vault economy: none, `vault` or `default`. */
    fun isVault(provider: String?): Boolean = provider.isNullOrBlank() || provider.trim().lowercase() in VAULT_NAMES

    /**
     * [amount] as [economy] writes it through [EconomyProvider.format], or [plain] when there is no economy or it
     * formats no amount. The economy's text can hold legacy color codes or tags of its own format, so it is inserted
     * into a message as written.
     */
    fun format(economy: EconomyProvider?, amount: BigDecimal): String {
        val formatted = try {
            economy?.format(amount)
        } catch (_: IllegalArgumentException) {
            null
        }
        return formatted ?: plain(amount)
    }

    /** [amount] as digits with at least two decimal places, such as `12.50` or `1000.00`. */
    fun plain(amount: BigDecimal): String {
        val stripped = amount.stripTrailingZeros()
        return stripped.setScale(maxOf(2, stripped.scale())).toPlainString()
    }
}
