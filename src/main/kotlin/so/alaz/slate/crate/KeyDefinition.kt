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

/**
 * What a physical key is built from: its key material, or an item of one [CustomItemPlugin]. There is one provider
 * for each [CustomItemPlugin], in the order the key editor offers them.
 */
enum class KeyProvider(
    /** The value `key.provider` is saved as. */
    val providerId: String,
    /** The item plugin a key of this provider is built by, or null for a vanilla key. */
    val plugin: CustomItemPlugin?,
) {
    Vanilla("vanilla", null),
    Nexo(CustomItemPlugin.NEXO),
    ItemsAdder(CustomItemPlugin.ITEMSADDER),
    Oraxen(CustomItemPlugin.ORAXEN),
    CraftEngine(CustomItemPlugin.CRAFTENGINE),
    MMOItems(CustomItemPlugin.MMOITEMS),
    HeadDatabase(CustomItemPlugin.HEADDATABASE),
    ;

    constructor(plugin: CustomItemPlugin) : this(plugin.key(), plugin)

    companion object {
        /**
         * Reads a `key.provider` value: `vanilla`, or a [CustomItemPlugin] key or alias such as `ia` or `hdb`, in any
         * letter case and with surrounding white space ignored. A null or blank value is [Vanilla].
         *
         * @return the provider, or null when the value names none
         */
        fun parse(raw: String?): KeyProvider? {
            val normalized = raw?.trim()?.lowercase()
            if (normalized.isNullOrBlank()) return Vanilla
            if (normalized == Vanilla.providerId) return Vanilla
            val plugin = CustomItemPlugin.byKey(normalized) ?: return null
            return of(plugin)
        }

        /**
         * The provider of a crate file's key: [provider], its `key.provider`, read as [parse] reads it, or when
         * [provider] is null or blank and [itemId], its `key.item-id`, starts with a [CustomItemPlugin] key or alias
         * and a colon, as in `nexo:ruby`, the provider of that plugin, as a reward item reads an `item-id` without a
         * `provider`.
         *
         * @return the provider, or null when [provider] names none
         */
        fun of(provider: String?, itemId: String?): KeyProvider? {
            if (!provider.isNullOrBlank()) return parse(provider)
            val id = itemId?.trim().orEmpty()
            if (!CustomItemReference.namesPlugin(id)) return Vanilla
            return CustomItemPlugin.byKey(id.substringBefore(':'))?.let(::of) ?: Vanilla
        }

        /** The provider of keys built by [plugin], or null when Slate has none for it. */
        fun of(plugin: CustomItemPlugin): KeyProvider? = entries.firstOrNull { it.plugin == plugin }

        /** The values [parse] accepts, written for a message, such as `vanilla, nexo, itemsadder (or ia), ...`. */
        fun accepted(): String = "${Vanilla.providerId}, ${CustomItemReference.pluginKeys(entries.mapNotNull { it.plugin })}"
    }
}
