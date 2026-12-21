package so.alaz.slate.gui.animation

import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.Prize

/** The display item an opening animation shows for each prize it can show. */
fun interface PrizeDisplay {
    /** The display item of [prize]. An inventory copies it when it is placed, so it is never changed. */
    fun of(prize: Prize): ItemStack

    companion object {
        /**
         * Builds the display item of [prize] and of each of [decoys] once, through [AnimationItemFactory], and returns
         * the display that hands them out by prize id. Throws what building an item throws. The returned display
         * throws [IllegalArgumentException] for a prize whose id is not among them.
         */
        fun build(prize: Prize, decoys: List<Prize>): PrizeDisplay {
            val items = LinkedHashMap<String, ItemStack>()
            (listOf(prize) + decoys).forEach { shown ->
                if (shown.id !in items) items[shown.id] = AnimationItemFactory.fromPrize(shown)
            }
            return PrizeDisplay { shown ->
                items[shown.id] ?: throw IllegalArgumentException("No display item was built for prize '${shown.id}'")
            }
        }
    }
}
