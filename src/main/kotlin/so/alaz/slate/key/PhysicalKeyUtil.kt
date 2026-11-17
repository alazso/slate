package so.alaz.slate.key

import org.bukkit.Bukkit
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import so.alaz.slate.SlateKeys
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.util.ItemUtil

object PhysicalKeyUtil {
    fun markAsKey(item: ItemStack, crateId: String): ItemStack {
        ItemUtil.setData(item, SlateKeys.KEY_IS_SLATE_KEY, PersistentDataType.BYTE, 1)
        ItemUtil.setData(item, SlateKeys.KEY_CRATE_ID, PersistentDataType.STRING, crateId)
        return item
    }

    fun markAsKey(item: ItemStack, crate: CrateDefinition): ItemStack {
        stampSlateIdentity(item, crate)
        return item
    }

    fun isSlateKey(item: ItemStack): Boolean =
        ItemUtil.getData(item, SlateKeys.KEY_IS_SLATE_KEY, PersistentDataType.BYTE)?.toInt() == 1

    fun crateId(item: ItemStack): String? =
        ItemUtil.getData(item, SlateKeys.KEY_CRATE_ID, PersistentDataType.STRING)

    /**
     * The crate file name a key item is tagged with, or null when the item is not a key. Slate's own tag is read
     * first, then the CrazyCrates key tag. Name, lore, material, model and provider are not compared, so editing a
     * crate's key look never invalidates keys already in inventories.
     *
     * The CrazyCrates tag is ignored while CrazyCrates is enabled, since CrazyCrates opens its own keys on the same
     * click and one key would open a crate in both plugins.
     */
    fun keyCrateId(item: ItemStack): String? {
        if (isSlateKey(item)) return crateId(item)?.trim()?.ifBlank { null }
        if (crazyCratesEnabled()) return null
        return crazyCratesCrateId(item)
    }

    private fun crazyCratesEnabled(): Boolean =
        runCatching { Bukkit.getPluginManager().isPluginEnabled("CrazyCrates") }.getOrDefault(false)

    /** The crate name in a CrazyCrates key tag, without a `.yml` suffix, or null when the item has no such tag. */
    fun crazyCratesCrateId(item: ItemStack): String? {
        val pdc = item.itemMeta?.persistentDataContainer ?: return null
        if (!pdc.has(CRAZYCRATES_KEY_TAG, PersistentDataType.STRING)) return null
        return pdc.get(CRAZYCRATES_KEY_TAG, PersistentDataType.STRING)
            ?.trim()
            ?.removeSuffix(".yml")
            ?.ifBlank { null }
    }

    private val CRAZYCRATES_KEY_TAG = NamespacedKey("crazycrates", "crazycrates_crate_key")

    fun stampSlateIdentity(item: ItemStack, crate: CrateDefinition): ItemStack {
        item.editMeta { meta ->
            val pdc = meta.persistentDataContainer
            pdc.set(SlateKeys.KEY_IS_SLATE_KEY, PersistentDataType.BYTE, 1)
            pdc.set(SlateKeys.KEY_CRATE_ID, PersistentDataType.STRING, crate.id)
            pdc.set(SlateKeys.KEY_PROVIDER_TYPE, PersistentDataType.STRING, crate.keyDefinition.provider.providerId)
            val providerItemId = crate.keyDefinition.providerItemId?.trim().orEmpty().ifBlank { null }
            if (providerItemId != null) {
                pdc.set(SlateKeys.KEY_PROVIDER_ITEM_ID, PersistentDataType.STRING, providerItemId)
            } else {
                pdc.remove(SlateKeys.KEY_PROVIDER_ITEM_ID)
            }
            val customItemId = crate.keyDefinition.customItemId?.trim().orEmpty().ifBlank { null }
            if (crate.keyDefinition.provider == KeyProvider.Vanilla && customItemId != null) {
                pdc.set(SlateKeys.KEY_CUSTOM_ITEM_ID, PersistentDataType.STRING, customItemId)
            } else {
                pdc.remove(SlateKeys.KEY_CUSTOM_ITEM_ID)
            }
        }
        return item
    }

    fun providerType(item: ItemStack): KeyProvider? =
        KeyProvider.parse(ItemUtil.getData(item, SlateKeys.KEY_PROVIDER_TYPE, PersistentDataType.STRING))

    fun providerItemId(item: ItemStack): String? =
        ItemUtil.getData(item, SlateKeys.KEY_PROVIDER_ITEM_ID, PersistentDataType.STRING)?.trim().orEmpty().ifBlank { null }

    fun customModelData(item: ItemStack): List<Float> = readCustomModelData(item)

    private fun readCustomModelData(item: ItemStack): List<Float> {
        runCatching {
            val dataComponentTypes = Class.forName("io.papermc.paper.datacomponent.DataComponentTypes")
            val customModelDataType = dataComponentTypes.getField("CUSTOM_MODEL_DATA").get(null)
            val getDataMethod = item.javaClass.methods.firstOrNull { it.name == "getData" && it.parameterCount == 1 }
                ?: return@runCatching null
            val customModelData = getDataMethod.invoke(item, customModelDataType) ?: return@runCatching null
            @Suppress("UNCHECKED_CAST")
            return (customModelData.javaClass.getMethod("floats").invoke(customModelData) as? List<Float>) ?: emptyList()
        }.getOrNull()?.let { return it }

        val legacy = runCatching {
            val meta = item.itemMeta ?: return@runCatching null
            val hasMethod = meta.javaClass.methods.firstOrNull {
                it.name == "hasCustomModelData" && it.parameterCount == 0
            }
            if (hasMethod != null) {
                val has = hasMethod.invoke(meta) as? Boolean ?: false
                if (!has) return@runCatching null
            }
            val getMethod = meta.javaClass.methods.firstOrNull {
                it.name == "getCustomModelData" && it.parameterCount == 0
            } ?: return@runCatching null
            val value = getMethod.invoke(meta)
            when (value) {
                is Number -> value.toFloat()
                else -> null
            }
        }.getOrNull()
        return if (legacy != null) listOf(legacy.toFloat()) else emptyList()
    }
}
