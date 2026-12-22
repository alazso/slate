package so.alaz.slate.crate

import so.alaz.slate.item.CustomItemReference

data class Prize(
    val id: String,
    val name: String,
    val tier: String?,
    val weight: Int,
    val chance: Double? = null,
    val broadcast: Boolean,
    val broadcastMessage: String,
    val items: List<PrizeItem>,
    val commands: List<String>,
    val messages: List<String>,
    val grants: List<PrizeGrant> = emptyList(),
) {
    /** What winning this prize broadcasts: [broadcastMessage] when [broadcast] is on and it is not blank, else null. */
    val announcement: String?
        get() = broadcastMessage.takeIf { broadcast && it.isNotBlank() }
}

/**
 * One item of a prize: [serialized] when set, otherwise the custom item [customItem] names when set, otherwise
 * [material].
 *
 * [ignoredItemId] is an `itemId` the crate file gives that names no custom item, kept so that saving the file writes
 * it back unchanged. It is never built.
 */
data class PrizeItem(
    val material: String = "",
    val amount: Int = 1,
    val customItem: CustomItemReference? = null,
    val serialized: String? = null,
    val customModelData: List<Float> = emptyList(),
    val pdc: Map<String, String> = emptyMap(),
    val ignoredItemId: String? = null,
)
