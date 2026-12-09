package so.alaz.slate.opening

/**
 * Thrown by prize delivery when the items of the prize do not all fit in the player's inventory. Callers keep the
 * prize pending and do not report this exception as an error.
 */
internal class InventoryFullException(prizeId: String) :
    IllegalStateException("Inventory full while delivering prize '$prizeId'")
