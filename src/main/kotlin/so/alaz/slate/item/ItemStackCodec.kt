package so.alaz.slate.item

import java.util.Base64
import org.bukkit.inventory.ItemStack
import so.alaz.slate.util.LogUtil

object ItemStackCodec {
    fun serialize(item: ItemStack): String? =
        runCatching {
            Base64.getEncoder().encodeToString(item.serializeAsBytes())
        }.onFailure {
            LogUtil.error("item", "Failed to serialize an item stack", it)
        }.getOrNull()

    fun deserialize(serialized: String): ItemStack? =
        runCatching {
            ItemStack.deserializeBytes(Base64.getDecoder().decode(serialized))
        }.onFailure {
            LogUtil.error("item", "Failed to deserialize an item stack", it)
        }.getOrNull()

    /**
     * The Base64 text of the bytes [ItemStack.serializeAsBytes] writes for one unit of [item], which keep every data
     * component of the item. Throws when the item cannot be serialized, such as an empty stack.
     */
    fun encodeOne(item: ItemStack): String = Base64.getEncoder().encodeToString(item.asOne().serializeAsBytes())

    /** The stack [encodeOne] or [serialize] encoded as [text]. Throws when [text] does not decode. */
    fun decode(text: String): ItemStack = ItemStack.deserializeBytes(Base64.getDecoder().decode(text))
}
