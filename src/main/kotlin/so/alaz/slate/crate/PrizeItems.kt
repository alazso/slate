package so.alaz.slate.crate

import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException

/** Reads the `items` list of a prize in a crate file. */
object PrizeItems {
    /**
     * Reads each entry of [raw]: a string is a material, and a map gives `material`, `amount`, `serialized`,
     * `customModelData`, `pdc` and the custom item of [customItemOf], or [PrizeItem.ignoredItemId] when its `itemId`
     * names none. Entries of any other type are skipped.
     *
     * @throws InvalidItemReferenceException if a map names a custom item that [customItemOf] refuses
     */
    fun parse(raw: List<*>?): List<PrizeItem> {
        if (raw.isNullOrEmpty()) return emptyList()
        return raw.mapNotNull { entry ->
            when (entry) {
                is String -> PrizeItem(material = entry, amount = 1)
                is Map<*, *> -> {
                    val itemId = entry["itemId"] as? String
                    val customItem = customItemOf(entry["adapter"] as? String, itemId)
                    PrizeItem(
                        material = (entry["material"] as? String).orEmpty(),
                        amount = (entry["amount"] as? Number)?.toInt() ?: 1,
                        customItem = customItem,
                        ignoredItemId = itemId?.trim()?.takeIf { customItem == null && it.isNotEmpty() },
                        serialized = entry["serialized"] as? String,
                        customModelData = (entry["customModelData"] as? List<*>)
                            ?.mapNotNull { (it as? Number)?.toFloat() }
                            .orEmpty(),
                        pdc = (entry["pdc"] as? Map<*, *>)?.entries
                            ?.mapNotNull { (k, v) ->
                                val key = k as? String ?: return@mapNotNull null
                                val value = v?.toString() ?: return@mapNotNull null
                                key to value
                            }
                            ?.toMap()
                            .orEmpty(),
                    )
                }

                else -> null
            }
        }
    }

    /**
     * The custom item an item map names with its `itemId`, written `<plugin>:<id>`, or with an `adapter` that names
     * the plugin and an `itemId` that is the plugin's own id. An `adapter` of `vanilla` names none, and so does an
     * `itemId` without an `adapter` that does not start with a plugin's key or alias.
     *
     * @throws InvalidItemReferenceException if the `adapter` names no item plugin, is given without an `itemId`, or
     *     the id is refused
     */
    fun customItemOf(adapter: String?, itemId: String?): CustomItemReference? {
        val plugin = adapter?.trim().orEmpty()
        val id = itemId?.trim().orEmpty()
        if (plugin.equals(VANILLA, ignoreCase = true)) return null
        if (plugin.isNotEmpty()) {
            if (id.isEmpty()) {
                throw InvalidItemReferenceException("adapter '$plugin' is given without an itemId")
            }
            return CustomItemReference.of(plugin, id)
        }
        if (!CustomItemReference.namesPlugin(id)) return null
        return CustomItemReference.parse(id)
    }

    private const val VANILLA = "vanilla"
}
