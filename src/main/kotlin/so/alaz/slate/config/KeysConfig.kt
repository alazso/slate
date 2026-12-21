package so.alaz.slate.config

/** The `keys` section of `config.yml`. */
data class KeysConfig(
    /** `keys.inventory-full`: what happens to the physical keys of a give that do not fit in the inventory. */
    val inventoryFull: InventoryFull = InventoryFull.DROP,
)

/** What happens to the physical keys of a give that do not fit in the player's inventory. */
enum class InventoryFull(val id: String) {
    /** They are dropped at the player's feet. */
    DROP("drop"),

    /** They are credited to the player as virtual keys of the same crate. */
    VIRTUAL("virtual"),
    ;

    companion object {
        /** The value whose [id] is [raw], ignoring case and surrounding whitespace, or null when none is. */
        fun parse(raw: String?): InventoryFull? = entries.firstOrNull { it.id == raw?.trim()?.lowercase() }
    }
}
