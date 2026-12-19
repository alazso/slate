package so.alaz.slate.opening

import io.mockk.every
import io.mockk.mockk
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory

/**
 * Storage slots that a mocked [PlayerInventory] fills as `Inventory.addItem` does: each stack first tops up the slots
 * holding a similar stack, then takes empty slots, each slot holding up to 64, and what does not fit is returned under
 * the index of its argument. [given] counts how many of each material went in.
 */
class InventorySlots(size: Int) {
    private val held = arrayOfNulls<ItemStack>(size)
    private val amounts = IntArray(size)

    /** How many of each material [add] put into the slots. */
    val given: MutableMap<Material, Int> = mutableMapOf()

    /** Makes [inventory] add items to and read its storage from these slots. */
    fun install(inventory: PlayerInventory) {
        every { inventory.addItem(*anyVararg()) } answers {
            add(args.flatMap { if (it is Array<*>) it.toList() else listOf(it) }.filterIsInstance<ItemStack>())
        }
        every { inventory.storageContents } answers { held.copyOf() }
    }

    /** Fills every slot but the last [emptySlots] with a full stack of stone. */
    fun fill(emptySlots: Int = 0) {
        clear()
        for (slot in 0 until held.size - emptySlots) {
            put(slot, stack(Material.STONE, MAX), MAX)
        }
    }

    /** Puts [amount] of [material] into [slot]. */
    fun put(slot: Int, material: Material, amount: Int) = put(slot, stack(material, amount), amount)

    /** Empties every slot. */
    fun clear() {
        held.fill(null)
        amounts.fill(0)
    }

    private fun put(slot: Int, stack: ItemStack, amount: Int) {
        held[slot] = stack
        amounts[slot] = amount
    }

    private fun add(stacks: List<ItemStack>): HashMap<Int, ItemStack> {
        val overflow = hashMapOf<Int, ItemStack>()
        stacks.forEachIndexed { argument, stack ->
            val amount = stack.amount
            if (amount <= 0) return@forEachIndexed
            var remaining = amount
            for (slot in held.indices) {
                val slotStack = held[slot] ?: continue
                if (remaining == 0) break
                if (amounts[slot] < MAX && slotStack.isSimilar(stack)) {
                    val moved = minOf(remaining, MAX - amounts[slot])
                    amounts[slot] += moved
                    remaining -= moved
                }
            }
            for (slot in held.indices) {
                if (remaining == 0) break
                if (held[slot] == null) {
                    val moved = minOf(remaining, MAX)
                    put(slot, stack(stack.type, moved), moved)
                    remaining -= moved
                }
            }
            if (amount - remaining > 0) given.merge(stack.type, amount - remaining, Int::plus)
            if (remaining > 0) overflow[argument] = stack(stack.type, remaining)
        }
        return overflow
    }

    companion object {
        private const val MAX = 64

        /**
         * A mocked stack of [amount] of [material], with a max stack size of 64, similar to every stack of the same
         * material, whose amount can be set, and whose clone is such a stack of the same amount.
         */
        fun stack(material: Material, amount: Int): ItemStack {
            var current = amount
            val stack = mockk<ItemStack>(relaxed = true)
            every { stack.type } returns material
            every { stack.amount } answers { current }
            every { stack.amount = any() } answers { current = firstArg() }
            every { stack.maxStackSize } returns MAX
            every { stack.isSimilar(any()) } answers { firstArg<ItemStack?>()?.type == material }
            every { stack.clone() } answers { stack(material, current) }
            return stack
        }
    }
}
