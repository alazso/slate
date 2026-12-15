package so.alaz.slate.key

import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CratePlaceholderResolver
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.item.ItemBuildOutcome
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.ItemOverlay
import so.alaz.taffy.hooks.CustomItems

/**
 * Builds the physical key item of a crate: the custom item its key names through [ItemFactory], or its key material.
 * The item plugin runs on the calling thread, so call on the thread that owns the item.
 */
internal object KeyItems {
    /**
     * Builds [amount] keys of [crate] in one stack, with the key's name, lore, glint and model, and without Slate's
     * key tag.
     *
     * @throws CrateConfigException naming the crate and the reason when no item is built
     */
    fun mint(crate: CrateDefinition, amount: Int): ItemStack {
        val (customItem, outcome) = build(crate, amount)
        return outcome.item ?: throw CrateConfigException(describeMiss(crate, customItem, outcome))
    }

    /**
     * Builds one key of [crate] whose key names a custom item, and gives the reason none is built, or null when one
     * is or when the item plugin is still loading its items. A vanilla key is not built, since its material is checked
     * when the crate file is validated.
     */
    fun validate(crate: CrateDefinition): String? {
        if (crate.keyDefinition.provider.plugin == null) return null
        val (customItem, outcome) = try {
            build(crate, 1)
        } catch (failure: CrateConfigException) {
            return failure.message
        }
        if (outcome.item != null || outcome.customItemMiss == CustomItems.Built.Reason.NOT_READY) return null
        return describeMiss(crate, customItem, outcome)
    }

    private fun build(crate: CrateDefinition, amount: Int): Pair<CustomItemReference?, ItemBuildOutcome> {
        val key = crate.keyDefinition
        val customItem = try {
            key.customItem()
        } catch (invalid: InvalidItemReferenceException) {
            throw CrateConfigException("key.providerItemId of crate '${crate.id}': ${invalid.message}")
        }
        val name = CratePlaceholderResolver.render(key.name, crate)
        val lore = CratePlaceholderResolver.renderLore(key.lore, crate)
        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(
                material = key.material.name.takeIf { customItem == null },
                customItem = customItem,
                amount = amount,
                overlay = ItemOverlay(
                    name = if (customItem == null) name else name.takeIf { it.isNotBlank() },
                    lore = if (customItem == null) lore else lore.takeIf { it.isNotEmpty() },
                    glint = key.glowing,
                    customModelData = key.customModelData,
                    itemModel = key.customItemId,
                ),
            ),
        )
        return customItem to outcome
    }

    private fun describeMiss(
        crate: CrateDefinition,
        customItem: CustomItemReference?,
        outcome: ItemBuildOutcome,
    ): String =
        if (customItem != null) {
            "key.providerItemId of crate '${crate.id}': ${ItemFactory.describeMiss(customItem, outcome.customItemMiss)}"
        } else {
            "key.material of crate '${crate.id}': ${crate.keyDefinition.material} was not built"
        }
}
