package so.alaz.slate.item

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.slate.gui.GuiText
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.hooks.CustomItems

/**
 * The item a menu or display shows in place of a custom item that was not built: a [MATERIAL] stack named after the
 * reference, with the reason as its lore, from [MessageKeys.GUI_COMMON_MISSING_ITEM_NAME] and
 * [MessageKeys.GUI_COMMON_MISSING_ITEM_LORE]. It is never delivered to a player as a reward or a key.
 */
object MissingItemPlaceholder {
    /** The material of the placeholder. */
    val MATERIAL: Material = Material.BARRIER

    fun create(reference: CustomItemReference, reason: CustomItems.Built.Reason): ItemStack {
        val values = mapOf("item" to reference.text, "reason" to ItemFactory.describeReason(reference, reason))
        val item = ItemStack(MATERIAL)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_COMMON_MISSING_ITEM_NAME, values))
            meta.lore(GuiText.lore(MessageKeys.GUI_COMMON_MISSING_ITEM_LORE, values))
        }
        return item
    }
}
