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
}
