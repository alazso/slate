package so.alaz.slate.crate

import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException

/** Reads the `items` list of a prize in a crate file. */
object PrizeItems {
    /**
     * Reads each entry of [raw]: a string is a material, and a map gives `material`, `amount`, `serialized`,
     * `custom-model-data`, a number or a list of numbers as the key section takes it, `item-model`, `pdc` and the custom
     * item of [customItemOf], or [PrizeItem.ignoredItemId] when its `item-id` names none. Entries of any other type are
     * skipped.
     *
     * @throws InvalidItemReferenceException if a map names a custom item that [customItemOf] refuses
     */
    fun parse(raw: List<*>?): List<PrizeItem> {
        if (raw.isNullOrEmpty()) return emptyList()
        return raw.mapNotNull { entry ->
            when (entry) {
                is String -> PrizeItem(material = entry, amount = 1)
                is Map<*, *> -> {
                    val itemId = entry["item-id"] as? String
                    val customItem = customItemOf(entry["provider"] as? String, itemId)
                    PrizeItem(
                        material = (entry["material"] as? String).orEmpty(),
                        amount = (entry["amount"] as? Number)?.toInt() ?: 1,
                        customItem = customItem,
                        ignoredItemId = itemId?.trim()?.takeIf { customItem == null && it.isNotEmpty() },
                        serialized = entry["serialized"] as? String,
                        customModelData = modelData(entry["custom-model-data"]),
                        itemModel = (entry["item-model"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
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
     * The custom item an item map names with its `item-id`, written `<plugin>:<id>`, or with a `provider` that names
     * the plugin and an `item-id` that is the plugin's own id. A `provider` of `vanilla` names none, and so does an
     * `item-id` without a `provider` that does not start with a plugin's key or alias.
     *
     * @throws InvalidItemReferenceException if the `provider` names no item plugin, is given without an `item-id`, or
     *     the id is refused
     */
    fun customItemOf(provider: String?, itemId: String?): CustomItemReference? {
        val plugin = provider?.trim().orEmpty()
        val id = itemId?.trim().orEmpty()
        if (plugin.equals(VANILLA, ignoreCase = true)) return null
        if (plugin.isNotEmpty()) {
            if (id.isEmpty()) {
                throw InvalidItemReferenceException("provider '$plugin' is given without an item-id")
            }
            return CustomItemReference.of(plugin, id)
        }
        if (!CustomItemReference.namesPlugin(id)) return null
        return CustomItemReference.parse(id)
    }

    /** The custom model data [raw] gives: one number, or the numbers of a list. */
    private fun modelData(raw: Any?): List<Float> = when (raw) {
        is Number -> listOf(raw.toFloat())
        is List<*> -> raw.mapNotNull { (it as? Number)?.toFloat() }
        else -> emptyList()
    }

    private const val VANILLA = "vanilla"
}
