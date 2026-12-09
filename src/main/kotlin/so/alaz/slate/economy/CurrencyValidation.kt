package so.alaz.slate.economy

object CurrencyValidation {
    /** Provider id of Slate's internal currency, which crate costs and grants reject. */
    const val UNSUPPORTED_INTERNAL_PROVIDER_ID = "slate"

    private val idRegex = Regex("^[a-z][a-z0-9_]*$")
    private val providerRegex = Regex("^[a-z][a-z0-9_-]*$")

    fun isValidCurrencyId(value: String): Boolean = idRegex.matches(value)

    fun isValidProviderId(value: String): Boolean = providerRegex.matches(value)
}
