package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemOverlay
import so.alaz.slate.message.MessageKeys

internal data class KeyEditorDraft(
    var name: String,
    var lore: List<String>,
    var material: Material,
    var customModelData: List<Float>,
    var customItemId: String?,
    var provider: KeyProvider,
    var providerItemId: String?,
    var glowing: Boolean,
) {
    companion object {
        fun fromCrate(crate: CrateDefinition): KeyEditorDraft {
            val key = crate.keyDefinition
            return KeyEditorDraft(
                name = key.name,
                lore = key.lore,
                material = key.material,
                customModelData = key.customModelData,
                customItemId = key.customItemId,
                provider = key.provider,
                providerItemId = key.providerItemId,
                glowing = key.glowing,
            )
        }

        /** The provider after [current] in the order the key editor offers them, back to the first after the last. */
        fun nextProvider(current: KeyProvider): KeyProvider {
            val values = KeyProvider.entries
            return values[(values.indexOf(current) + 1).mod(values.size)]
        }
    }

    /**
     * The message under which the provider tile describes [provider], and its values: `providers`, every provider the
     * tile cycles through, and for an item plugin `form`, the form its item id is written in.
     */
    fun providerDetails(): Pair<String, Map<String, Any?>> {
        val providers = KeyProvider.entries.joinToString(", ") { it.providerId }
        val plugin = provider.plugin
            ?: return MessageKeys.GUI_KEY_EDITOR_PROVIDER_VANILLA_LORE to mapOf("providers" to providers)
        return MessageKeys.GUI_KEY_EDITOR_PROVIDER_LORE to
            mapOf("providers" to providers, "form" to CustomItemReference.expectedForm(plugin))
    }

    fun toBuildRequest(includeTextOverlay: Boolean): ItemBuildRequest =
        ItemBuildRequest(
            material = material.name,
            customItem = provider.plugin?.let { plugin ->
                runCatching { CustomItemReference.of(plugin, providerItemId.orEmpty()) }.getOrNull()
            },
            amount = 1,
            overlay = ItemOverlay(
                name = name.takeIf { includeTextOverlay && it.isNotBlank() },
                lore = lore.takeIf { includeTextOverlay && it.isNotEmpty() },
                glint = glowing,
                customModelData = customModelData,
                itemModel = customItemId,
            ),
        )

    fun writeToYaml(yaml: YamlConfiguration) {
        yaml.set("key.name", name)
        yaml.set("key.lore", lore)
        yaml.set("key.material", material.name)
        yaml.set("key.provider", provider.providerId)
        yaml.set("key.providerItemId", providerItemId?.takeIf { it.isNotBlank() })
        yaml.set("key.customModelData", customModelData.takeIf { it.isNotEmpty() })
        yaml.set("key.customItemId", customItemId?.takeIf { it.isNotBlank() })
        yaml.set("key.glowing", glowing)
    }
}
