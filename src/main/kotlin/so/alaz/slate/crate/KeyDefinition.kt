package so.alaz.slate.crate

import org.bukkit.Material
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.taffy.hooks.CustomItemPlugin

data class KeyDefinition(
    val name: String,
    val lore: List<String>,
    val material: Material,
    val customModelData: List<Float>,
    val customItemId: String?,
    val provider: KeyProvider,
    val providerItemId: String?,
    val glowing: Boolean,
) {
    /**
     * The custom item the key is built from: [providerItemId] read as an id of [provider]'s plugin, or null for a
     * [KeyProvider.Vanilla] key, which is built from [material].
     *
     * @throws InvalidItemReferenceException if [providerItemId] is blank or refused by the plugin's id form
     */
    fun customItem(): CustomItemReference? {
        val plugin = provider.plugin ?: return null
        return CustomItemReference.of(plugin, providerItemId.orEmpty())
    }
}

enum class KeyProvider(
    val providerId: String,
    /** The item plugin a key of this provider is built by, or null for a vanilla key. */
    val plugin: CustomItemPlugin?,
) {
    Vanilla("vanilla", null),
    Nexo("nexo", CustomItemPlugin.NEXO),
    CraftEngine("craftengine", CustomItemPlugin.CRAFTENGINE),
    ItemsAdder("itemsadder", CustomItemPlugin.ITEMSADDER),
    ;

    companion object {
        fun parse(raw: String?): KeyProvider? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrBlank()) return Vanilla
            return entries.firstOrNull { it.providerId == normalized }
        }
    }
}
