package so.alaz.slate.util

import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.toItemBuildRequest

object ItemUtil {
    fun <T : Any> setData(
        item: ItemStack,
        key: NamespacedKey,
        type: PersistentDataType<*, T>,
        value: T,
    ): ItemStack {
        item.editMeta { meta -> meta.persistentDataContainer.set(key, type, value) }
        return item
    }

    fun <T : Any> getData(
        item: ItemStack,
        key: NamespacedKey,
        type: PersistentDataType<*, T>,
    ): T? = item.itemMeta?.persistentDataContainer?.get(key, type)

    /**
     * Formats the value stored under [key] whatever its type. Paper throws when a value is read with the
     * wrong type, so the type is matched with `has` before reading.
     */
    fun describeData(
        container: PersistentDataContainer,
        key: NamespacedKey,
    ): String {
        val type = describableTypes.firstOrNull { container.has(key, it) } ?: return "<unsupported type>"
        return when (val value = container.get(key, type)) {
            is ByteArray -> value.contentToString()
            is IntArray -> value.contentToString()
            is LongArray -> value.contentToString()
            else -> value.toString()
        }
    }

    private val describableTypes: List<PersistentDataType<*, *>> = listOf(
        PersistentDataType.STRING,
        PersistentDataType.INTEGER,
        PersistentDataType.LONG,
        PersistentDataType.DOUBLE,
        PersistentDataType.FLOAT,
        PersistentDataType.SHORT,
        PersistentDataType.BYTE,
        PersistentDataType.BYTE_ARRAY,
        PersistentDataType.INTEGER_ARRAY,
        PersistentDataType.LONG_ARRAY,
    )

    /**
     * Builds [item] of the prize [prizeId] and splits it into stacks no larger than the item's max stack size.
     *
     * @throws IllegalStateException naming the item, the prize and, for a custom item, why it was not built, or for a
     *     serialized stack that did not decode, why it did not
     */
    fun expandPrizeItem(item: PrizeItem, prizeId: String): List<ItemStack> {
        val outcome = ItemFactory.buildOutcome(item.toItemBuildRequest())
        val baseStack = outcome.item ?: run {
            val customItem = item.customItem
            val undecodable = outcome.undecodable
            throw IllegalStateException(
                when {
                    customItem != null ->
                        "Prize item ${ItemFactory.describeMiss(customItem, outcome.customItemMiss)} in prize '$prizeId'"
                    undecodable != null ->
                        "The serialized prize item in prize '$prizeId' does not decode: $undecodable"
                    else -> "Invalid prize item '${item.material}' in prize '$prizeId'"
                },
            )
        }
        val maxStack = baseStack.type.maxStackSize.coerceAtLeast(1)
        val stacks = mutableListOf<ItemStack>()
        var remaining = baseStack.amount
        while (remaining > 0) {
            val take = minOf(remaining, maxStack)
            val clone = baseStack.clone()
            clone.amount = take
            stacks += clone
            remaining -= take
        }
        return stacks
    }
}
