package so.alaz.slate.economy

import java.util.UUID

enum class CurrencyAccountType {
    PLAYER,
    SERVER,
    GUILD,
    GLOBAL,
}

data class CurrencyAccount(
    val type: CurrencyAccountType,
    val id: String,
) {
    companion object {
        fun player(uuid: UUID): CurrencyAccount = CurrencyAccount(CurrencyAccountType.PLAYER, uuid.toString())
    }
}
