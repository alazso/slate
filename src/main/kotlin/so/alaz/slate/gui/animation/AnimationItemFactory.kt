package so.alaz.slate.gui.animation

import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.Prize
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.visualStackForPrizeItem
import so.alaz.slate.message.SlateText

internal object AnimationItemFactory {
    fun fromPrize(prize: Prize): ItemStack {
        return (prize.items.firstOrNull()
            ?.let { ItemFactory.visualStackForPrizeItem(it, Material.CHEST) }
            ?: ItemStack(Material.CHEST)).apply {
            editMeta { meta ->
                meta.displayName(SlateText.owner(prize.name))
                val lore = mutableListOf<Component>()
                prize.tier?.let { lore += SlateText.code("<gray>Tier: <yellow><tier></yellow></gray>", mapOf("tier" to it)) }
                lore += SlateText.code("<gray>Weight: <white><weight></white></gray>", mapOf("weight" to prize.weight))
                meta.lore(lore)
            }
        }
    }
}

