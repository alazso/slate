package so.alaz.slate.opening

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.util.ItemUtil

/** What giving one item of a prize did. */
internal sealed interface ItemOutcome {
    /** [given] of the item went into the inventory and [left] did not fit. */
    data class Placed(val given: Int, val left: Int) : ItemOutcome

    /** The item could not be built, so none of it was given. */
    data class Invalid(val failure: Exception) : ItemOutcome

    /** Adding the item to the inventory threw [failure], so how much of it was given is not known. */
    data class Unknown(val failure: Exception) : ItemOutcome
}

/** What running one reward command did. */
internal sealed interface CommandOutcome {
    /** The command ran. */
    data object Ran : CommandOutcome

    /** The server found no command to run, so nothing ran. */
    data object NotRun : CommandOutcome

    /** The command threw [failure], so whether it took effect is not known. */
    data class Unknown(val failure: Exception) : CommandOutcome
}

/** The item and command steps of a prize delivery, shared by an opening and a claim. Call on the player's thread. */
internal object PrizeDelivery {
    /**
     * Gives [player] the items of [prize] at the indexes of [owed], each up to the number [owed] maps it to, or all of
     * it where that is null, and returns what happened to each index. Every owed item is built before any is added, and
     * each goes into the inventory as far as it fits, in index order, as [org.bukkit.inventory.Inventory.addItem] adds
     * it. An index with no item in [prize] is [ItemOutcome.Invalid].
     */
    fun giveItems(player: Player, prize: Prize, owed: Map<Int, Int?>): Map<Int, ItemOutcome> {
        val outcomes = sortedMapOf<Int, ItemOutcome>()
        val built = mutableListOf<Pair<Int, List<ItemStack>>>()
        for ((index, amount) in owed.toSortedMap()) {
            try {
                val item = prize.items.getOrNull(index)
                    ?: throw IllegalStateException("Prize '${prize.id}' has no item ${index + 1}")
                val stacks = ItemUtil.expandPrizeItem(item, prize.id)
                built += index to if (amount == null) stacks else limit(stacks, amount)
            } catch (failure: Exception) {
                outcomes[index] = ItemOutcome.Invalid(failure)
            }
        }
        // Inventory.addItem may change the amounts of the stacks it is given, so the totals are read before it runs.
        val totals = built.map { (_, itemStacks) -> itemStacks.sumOf { it.amount } }
        val stacks = built.flatMap { it.second }
        val overflow = if (stacks.isEmpty()) {
            emptyMap()
        } else {
            try {
                player.inventory.addItem(*stacks.toTypedArray())
            } catch (failure: Exception) {
                built.forEach { (index, _) -> outcomes[index] = ItemOutcome.Unknown(failure) }
                return outcomes
            }
        }
        var argument = 0
        built.forEachIndexed { position, (index, itemStacks) ->
            var left = 0
            repeat(itemStacks.size) {
                left += overflow[argument]?.amount ?: 0
                argument++
            }
            outcomes[index] = ItemOutcome.Placed(given = totals[position] - left, left = left)
        }
        return outcomes
    }

    /**
     * Runs the reward commands of [prize] at [indexes], in order, as the console, with `%player%` replaced by the name
     * of [player], and returns the outcome of each command that started, stopping after the first that is not
     * [CommandOutcome.Ran].
     */
    fun runCommands(player: Player, prize: Prize, indexes: List<Int>): List<CommandOutcome> {
        val outcomes = mutableListOf<CommandOutcome>()
        for (index in indexes) {
            val command = prize.commands.getOrNull(index)
            val outcome = if (command == null) {
                CommandOutcome.NotRun
            } else {
                try {
                    val ran = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command.replace("%player%", player.name))
                    if (ran) CommandOutcome.Ran else CommandOutcome.NotRun
                } catch (failure: Exception) {
                    CommandOutcome.Unknown(failure)
                }
            }
            outcomes += outcome
            if (outcome != CommandOutcome.Ran) break
        }
        return outcomes
    }

    /** A name for [item] in a receipt: its custom item, its material, or `serialized item`. */
    fun describe(item: PrizeItem): String =
        item.customItem?.let { "${it.plugin.key()}:${it.id}" } ?: item.material.ifBlank { "serialized item" }

    /**
     * The first [units] of [stacks], fresh stacks that [ItemUtil.expandPrizeItem] built: a stack past [units] is left
     * out and the stack that reaches it is cut to size.
     */
    private fun limit(stacks: List<ItemStack>, units: Int): List<ItemStack> {
        var left = units
        val kept = mutableListOf<ItemStack>()
        for (stack in stacks) {
            if (left <= 0) break
            val take = minOf(stack.amount, left)
            if (take != stack.amount) stack.amount = take
            kept += stack
            left -= take
        }
        return kept
    }
}
