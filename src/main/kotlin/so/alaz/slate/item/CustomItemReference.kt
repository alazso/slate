package so.alaz.slate.item

import so.alaz.taffy.hooks.CustomItemPlugin

/**
 * A custom item a reward or key names: the [plugin] that builds it and the plugin's own [id] of the item, written
 * `<key>:<id>` as in `nexo:ruby`, `itemsadder:gems:ruby`, `oraxen:ruby`, `craftengine:default:topaz`,
 * `mmoitems:SWORD:CUTLASS` or `hdb:1234`.
 *
 * A CraftEngine id is `<namespace>:<id>` and an MMOItems id is `<TYPE>:<ID>`, so either one without its first part
 * is refused.
 *
 * @throws InvalidItemReferenceException if [id] is blank, or is a CraftEngine id without a namespace or an MMOItems
 *     id without a type
 */
data class CustomItemReference(val plugin: CustomItemPlugin, val id: String) {
    init {
        if (id.isBlank()) {
            throw InvalidItemReferenceException("'${plugin.key()}:$id' has no item id; expected ${expectedForm(plugin)}")
        }
        val qualified = id.indexOf(':').let { colon -> colon > 0 && colon < id.length - 1 }
        if (!qualified && plugin == CustomItemPlugin.CRAFTENGINE) {
            throw InvalidItemReferenceException(
                "'${plugin.key()}:$id' has no namespace; expected ${expectedForm(plugin)}, such as craftengine:default:topaz",
            )
        }
        if (!qualified && plugin == CustomItemPlugin.MMOITEMS) {
            throw InvalidItemReferenceException(
                "'${plugin.key()}:$id' has no item type; expected ${expectedForm(plugin)}, such as mmoitems:SWORD:CUTLASS",
            )
        }
    }

    /** The reference with the plugin's key, as [so.alaz.taffy.hooks.CustomItems.build] reads it. */
    val text: String
        get() = "${plugin.key()}:$id"

    override fun toString(): String = text

    companion object {
        /**
         * Reads a reference written `<key>:<id>`, where the key is a [CustomItemPlugin] key or alias in any letter
         * case. Surrounding white space is ignored.
         *
         * @throws InvalidItemReferenceException if the text names no plugin or its id is refused
         */
        fun parse(reference: String): CustomItemReference {
            val trimmed = reference.trim()
            val colon = trimmed.indexOf(':')
            val plugin = (if (colon > 0) CustomItemPlugin.byKey(trimmed.substring(0, colon)) else null)
                ?: throw InvalidItemReferenceException(
                    "'$trimmed' names no item plugin; expected <plugin>:<id> with a plugin of ${pluginKeys()}",
                )
            return CustomItemReference(plugin, trimmed.substring(colon + 1).trim())
        }

        /**
         * Reads a reference whose plugin is named apart from its id, as the `provider` and `item-id` of a reward item
         * or `key.provider` and `key.item-id` of a crate file give it. An id that starts with the same plugin's key or
         * alias and a colon is read without them, so `itemsadder` with `itemsadder:gems:ruby` is `itemsadder:gems:ruby`.
         *
         * @throws InvalidItemReferenceException if [plugin] names no [CustomItemPlugin] or the id is refused
         */
        fun of(plugin: String, id: String): CustomItemReference {
            val named = CustomItemPlugin.byKey(plugin)
                ?: throw InvalidItemReferenceException("'${plugin.trim()}' names no item plugin; expected one of ${pluginKeys()}")
            return of(named, id)
        }

        /**
         * Reads the id of [plugin] as [of] with a plugin name does.
         *
         * @throws InvalidItemReferenceException if the id is refused
         */
        fun of(plugin: CustomItemPlugin, id: String): CustomItemReference {
            val trimmed = id.trim()
            val colon = trimmed.indexOf(':')
            val own = if (colon > 0 && CustomItemPlugin.byKey(trimmed.substring(0, colon)) == plugin) {
                trimmed.substring(colon + 1).trim()
            } else {
                trimmed
            }
            return CustomItemReference(plugin, own)
        }

        /**
         * Whether [text] starts with a [CustomItemPlugin] key or alias and a colon, so that [parse] reads it as a
         * reference of that plugin.
         */
        fun namesPlugin(text: String): Boolean {
            val trimmed = text.trim()
            val colon = trimmed.indexOf(':')
            return colon > 0 && CustomItemPlugin.byKey(trimmed.substring(0, colon)) != null
        }

        /** The form a reference of [plugin] is written in, such as `craftengine:<namespace>:<id>`. */
        fun expectedForm(plugin: CustomItemPlugin): String =
            when (plugin) {
                CustomItemPlugin.ITEMSADDER -> "itemsadder:<namespace>:<id>"
                CustomItemPlugin.CRAFTENGINE -> "craftengine:<namespace>:<id>"
                CustomItemPlugin.MMOITEMS -> "mmoitems:<TYPE>:<ID>"
                CustomItemPlugin.HEADDATABASE -> "hdb:<id>"
                else -> "${plugin.key()}:<id>"
            }

        /**
         * The keys of [plugins] with their aliases, written for a message, such as
         * `itemsadder (or ia), nexo, oraxen`.
         */
        fun pluginKeys(plugins: List<CustomItemPlugin> = CustomItemPlugin.entries): String =
            plugins.joinToString(", ") { plugin ->
                when (plugin) {
                    CustomItemPlugin.ITEMSADDER -> "itemsadder (or ia)"
                    CustomItemPlugin.HEADDATABASE -> "headdatabase (or hdb)"
                    else -> plugin.key()
                }
            }
    }
}

/** A custom item reference that names no item plugin, or whose id the plugin's form refuses. */
class InvalidItemReferenceException(message: String) : IllegalArgumentException(message)
