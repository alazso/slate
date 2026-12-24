package so.alaz.slate.opening

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.ItemStackCodec
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.util.ItemUtil

/** What giving one item of a prize did. */
internal sealed interface ItemOutcome {
    /**
     * [given] of the item went into the inventory and [left] did not fit. [leftover] is one unit of what did not fit,
     * with the placeholders of its name and lore filled in, encoded by [ItemStackCodec.encodeOne], or null when all of
     * it fit or it could not be encoded.
     */
    data class Placed(val given: Int, val left: Int, val leftover: String? = null) : ItemOutcome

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
     * it where that is null, as [give] gives them for [winner]. An index with no item in [prize] is
     * [ItemOutcome.Invalid].
     */
    fun giveItems(player: Player, prize: Prize, owed: Map<Int, Int?>, winner: RewardWinner): Map<Int, ItemOutcome> =
        give(
            player,
            winner,
            owed.mapValues { (index, amount) ->
                Owed(fill = true) {
                    val item = prize.items.getOrNull(index)
                        ?: throw IllegalStateException("Prize '${prize.id}' has no item ${index + 1}")
                    val stacks = ItemUtil.expandPrizeItem(item, prize.id)
                    if (amount == null) stacks else limit(stacks, amount)
                }
            },
        )

    /**
     * Gives [player] the items of a pending prize [snapshot] of the prize [prizeId], keyed by their index in
     * [PrizeSnapshot.items], as [give] gives them for [winner]. A [SnapshotItem.Stack] is decoded and split into
     * stacks of its max stack size, and a [SnapshotItem.Unbuilt] is built as a prize item is. A stack whose
     * [SnapshotItem.Stack.filled] is true is given as stored, without its placeholders filled in again.
     */
    fun giveSnapshotItems(
        player: Player,
        prizeId: String,
        snapshot: PrizeSnapshot,
        winner: RewardWinner,
    ): Map<Int, ItemOutcome> =
        give(
            player,
            winner,
            snapshot.items.withIndex().associate { (index, item) ->
                index to Owed(fill = !(item is SnapshotItem.Stack && item.filled)) { stacksOf(item, prizeId) }
            },
        )

    /**
     * The stacks [item] of a pending prize of [prizeId] gives.
     *
     * @throws IllegalStateException if the item cannot be decoded or built
     */
    fun stacksOf(item: SnapshotItem, prizeId: String): List<ItemStack> = when (item) {
        is SnapshotItem.Stack -> {
            val unit = try {
                ItemStackCodec.decode(item.stack)
            } catch (failure: Exception) {
                throw IllegalStateException("A stored item of prize '$prizeId' could not be decoded", failure)
            }
            split(unit, item.amount)
        }

        is SnapshotItem.Unbuilt -> ItemUtil.expandPrizeItem(item.item, prizeId).let { stacks ->
            if (item.amount == null) stacks else limit(stacks, item.amount)
        }
    }

    /**
     * What a pending prize of [prize] gives for the items at the indexes of [owed], each up to the number [owed] maps
     * it to, or all of it where that is null. Each item that builds is a [SnapshotItem.Stack] of one encoded unit and
     * the number owed, with its placeholders not filled in, and each that does not build or encode is a
     * [SnapshotItem.Unbuilt] of its definition. Items are built through the custom item plugins, so call on a thread
     * that may build them.
     */
    fun snapshotItems(prize: Prize, owed: Map<Int, Int?>): Map<Int, SnapshotItem> =
        owed.toSortedMap().mapNotNull { (index, amount) ->
            val item = prize.items.getOrNull(index) ?: return@mapNotNull null
            val snapshot = try {
                val stacks = ItemUtil.expandPrizeItem(item, prize.id)
                SnapshotItem.Stack(ItemStackCodec.encodeOne(stacks.first()), amount ?: stacks.sumOf { it.amount })
            } catch (_: Exception) {
                SnapshotItem.Unbuilt(item, amount)
            }
            index to snapshot
        }.toMap()

    /**
     * Gives [player] the stacks each entry of [owed] builds, and returns what happened to each key. Every entry is
     * built before any is added, with the placeholders of its name and lore filled in for [winner] as
     * [RewardPlaceholders.itemFor] fills them when its [Owed.fill] is true, and each goes into the inventory as far as it fits, in key order, as
     * [org.bukkit.inventory.Inventory.addItem] adds it. An entry whose building throws is [ItemOutcome.Invalid].
     */
    private fun give(player: Player, winner: RewardWinner, owed: Map<Int, Owed>): Map<Int, ItemOutcome> {
        val outcomes = sortedMapOf<Int, ItemOutcome>()
        val built = mutableListOf<Pair<Int, List<ItemStack>>>()
        for ((index, item) in owed.toSortedMap()) {
            val stacks = try {
                item.build()
            } catch (failure: Exception) {
                outcomes[index] = ItemOutcome.Invalid(failure)
                continue
            }
            built += index to if (item.fill) stacks.map { RewardPlaceholders.itemFor(it, player, winner) } else stacks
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
            var leftover: ItemStack? = null
            repeat(itemStacks.size) {
                val rest = overflow[argument]
                if (rest != null && rest.amount > 0) {
                    left += rest.amount
                    if (leftover == null) leftover = rest
                }
                argument++
            }
            outcomes[index] = ItemOutcome.Placed(given = totals[position] - left, left = left, leftover = leftover?.let(::encode))
        }
        return outcomes
    }

    /**
     * Runs the reward commands of [prize] at [indexes] as [runCommands] runs them. An index with no command in [prize]
     * is [CommandOutcome.NotRun].
     */
    fun runCommands(player: Player, prize: Prize, indexes: List<Int>, winner: RewardWinner): List<CommandOutcome> =
        runCommands(player, indexes.map { prize.commands.getOrNull(it) }, winner)

    /**
     * Runs [commands], in order, as the console, with their placeholders filled in for [winner] and [player] as
     * [RewardPlaceholders.command] fills them, and returns the outcome of each command that started, stopping after
     * the first that is not [CommandOutcome.Ran]. A null command is [CommandOutcome.NotRun].
     */
    fun runCommands(player: Player, commands: List<String?>, winner: RewardWinner): List<CommandOutcome> {
        val outcomes = mutableListOf<CommandOutcome>()
        for (command in commands) {
            val outcome = if (command == null) {
                CommandOutcome.NotRun
            } else {
                try {
                    val filled = RewardPlaceholders.commandFor(command, player, winner)
                    val ran = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), filled)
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

    /** One unit of [stack] encoded by [ItemStackCodec.encodeOne], or null when it cannot be encoded. */
    private fun encode(stack: ItemStack): String? = try {
        ItemStackCodec.encodeOne(stack)
    } catch (_: Exception) {
        null
    }

    /** One item [give] gives: the stacks [build] builds, with their placeholders filled in when [fill] is true. */
    private class Owed(val fill: Boolean, val build: () -> List<ItemStack>)

    /** [amount] units of [unit] in stacks no larger than its max stack size. */
    private fun split(unit: ItemStack, amount: Int): List<ItemStack> {
        val maxStack = unit.maxStackSize.coerceAtLeast(1)
        val stacks = mutableListOf<ItemStack>()
        var remaining = amount
        while (remaining > 0) {
            val take = minOf(remaining, maxStack)
            stacks += unit.clone().also { it.amount = take }
            remaining -= take
        }
        return stacks
    }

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
