package so.alaz.slate.command.sub

import java.util.LinkedHashMap
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.MemoryConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.PrizeItems
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure

internal object RewardMutationSupport {
    /**
     * A prize of a crate file. [sourceId] is the id the prize has in the file it was read from, or null for a prize
     * the state created; [writeToYaml] keeps the settings of the prize at [sourceId] that the entry does not hold,
     * such as its `grants`.
     */
    data class RewardEntry(
        var id: String,
        val sourceId: String?,
        var name: String,
        var tier: String?,
        var weight: Int,
        var chance: Double?,
        var broadcast: Boolean,
        var broadcastMessage: String,
        val items: MutableList<PrizeItem>,
        val commands: MutableList<String>,
        val messages: MutableList<String>,
    )

    data class RewardState(
        val rewards: LinkedHashMap<String, RewardEntry>,
    )

    enum class Error {
        UNKNOWN_REWARD,
        REWARD_ALREADY_EXISTS,
        INVALID_REWARD_ID,
        INVALID_WEIGHT,
        INVALID_CHANCE,
        INVALID_MODE,
        INVALID_TIER,

        /** The change would leave the reward with no item, command, message or currency grant. */
        CONTENT_REQUIRED,
    }

    data class MutationResult(
        val success: Boolean,
        val error: Error? = null,
    )

    /** The `items` list at [path] of a crate file names a custom item that is refused, for the reason in [message]. */
    class RefusedItemsException(val path: String, cause: InvalidItemReferenceException) :
        IllegalArgumentException(cause.message, cause)

    fun fromCrate(crate: CrateDefinition): RewardState =
        RewardState(
            rewards = LinkedHashMap(
                crate.prizes
                    .sortedBy { it.id }
                    .associate { prize -> prize.id to prize.toEntry() },
            ),
        )

    /**
     * Reads the prizes of a crate file.
     *
     * @throws RefusedItemsException if a prize's `items` list names a custom item that is refused
     */
    fun fromYaml(yaml: YamlConfiguration): RewardState {
        val rewards = LinkedHashMap<String, RewardEntry>()
        yaml.getConfigurationSection("prizes")
            ?.getKeys(false)
            ?.sorted()
            ?.forEach { rewardId ->
                rewards[rewardId] = RewardEntry(
                    id = rewardId,
                    sourceId = rewardId,
                    name = yaml.getString("prizes.$rewardId.name", rewardId).orEmpty(),
                    tier = yaml.getString("prizes.$rewardId.tier"),
                    weight = yaml.getInt("prizes.$rewardId.weight", 0),
                    chance = (yaml.get("prizes.$rewardId.chance") as? Number)?.toDouble(),
                    broadcast = yaml.getBoolean("prizes.$rewardId.broadcast", false),
                    broadcastMessage = yaml.getString("prizes.$rewardId.broadcast-message", "").orEmpty(),
                    items = readItems(yaml, "prizes.$rewardId.items"),
                    commands = yaml.getStringList("prizes.$rewardId.commands").toMutableList(),
                    messages = yaml.getStringList("prizes.$rewardId.messages").toMutableList(),
                )
            }
        return RewardState(rewards = rewards)
    }

    fun createReward(
        state: RewardState,
        crate: CrateDefinition,
        rewardId: String,
    ): MutationResult {
        if (rewardId.isBlank()) return MutationResult(false, Error.INVALID_REWARD_ID)
        if (state.rewards.containsKey(rewardId)) return MutationResult(false, Error.REWARD_ALREADY_EXISTS)
        state.rewards[rewardId] = RewardEntry(
            id = rewardId,
            sourceId = null,
            name = rewardId,
            tier = crate.tiers.keys.firstOrNull().takeIf { crate.selection.structure == SelectionStructure.TIERS },
            weight = if (crate.selection.mode == SelectionMode.WEIGHTED) 1 else 0,
            chance = if (crate.selection.mode == SelectionMode.PERCENT) 1.0 else null,
            broadcast = false,
            broadcastMessage = "",
            items = mutableListOf(PrizeItem(material = "CHEST")),
            commands = mutableListOf(),
            messages = mutableListOf("<gray>You received $rewardId</gray>"),
        )
        return MutationResult(true)
    }

    fun deleteReward(state: RewardState, rewardId: String): MutationResult {
        if (!state.rewards.containsKey(rewardId)) return MutationResult(false, Error.UNKNOWN_REWARD)
        state.rewards.remove(rewardId)
        return MutationResult(true)
    }

    fun renameReward(
        state: RewardState,
        oldRewardId: String,
        newRewardId: String,
    ): MutationResult {
        if (newRewardId.isBlank()) return MutationResult(false, Error.INVALID_REWARD_ID)
        val entry = state.rewards[oldRewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        if (state.rewards.containsKey(newRewardId)) return MutationResult(false, Error.REWARD_ALREADY_EXISTS)
        state.rewards.remove(oldRewardId)
        entry.id = newRewardId
        state.rewards[newRewardId] = entry
        return MutationResult(true)
    }

    fun setRewardName(
        state: RewardState,
        rewardId: String,
        value: String,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        entry.name = value
        return MutationResult(true)
    }

    fun setRewardTier(
        state: RewardState,
        crate: CrateDefinition,
        rewardId: String,
        tier: String?,
    ): MutationResult {
        if (crate.selection.structure != SelectionStructure.TIERS) return MutationResult(false, Error.INVALID_MODE)
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        val tierId = tier?.trim().orEmpty()
        if (!crate.tiers.containsKey(tierId)) return MutationResult(false, Error.INVALID_TIER)
        entry.tier = tierId
        return MutationResult(true)
    }

    fun setRewardWeight(
        state: RewardState,
        crate: CrateDefinition,
        rewardId: String,
        weight: Int,
    ): MutationResult {
        if (crate.selection.mode != SelectionMode.WEIGHTED) return MutationResult(false, Error.INVALID_MODE)
        if (weight <= 0) return MutationResult(false, Error.INVALID_WEIGHT)
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        entry.weight = weight
        entry.chance = null
        return MutationResult(true)
    }

    fun setRewardChance(
        state: RewardState,
        crate: CrateDefinition,
        rewardId: String,
        chance: Double,
    ): MutationResult {
        if (crate.selection.mode != SelectionMode.PERCENT || crate.selection.structure != SelectionStructure.FLAT) {
            return MutationResult(false, Error.INVALID_MODE)
        }
        if (chance <= 0.0 || chance > 100.0) return MutationResult(false, Error.INVALID_CHANCE)
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        entry.chance = chance
        entry.weight = 0
        return MutationResult(true)
    }

    fun setBroadcast(
        state: RewardState,
        rewardId: String,
        enabled: Boolean,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        entry.broadcast = enabled
        return MutationResult(true)
    }

    fun setBroadcastMessage(
        state: RewardState,
        rewardId: String,
        message: String,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        entry.broadcastMessage = message
        return MutationResult(true)
    }

    /**
     * Puts [items] in place of the items of the reward. An empty [items] is refused with [Error.CONTENT_REQUIRED]
     * when the reward has no command or message and [hasGrants] is false.
     */
    fun setItems(
        state: RewardState,
        rewardId: String,
        items: List<PrizeItem>,
        hasGrants: Boolean = false,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        if (!keepsContent(items, entry.commands, entry.messages, hasGrants)) {
            return MutationResult(false, Error.CONTENT_REQUIRED)
        }
        entry.items.clear()
        entry.items.addAll(items)
        return MutationResult(true)
    }

    /**
     * Puts the commands of [commands] that are not blank in place of the commands of the reward. When none is left,
     * the change is refused with [Error.CONTENT_REQUIRED] when the reward has no item or message and [hasGrants] is
     * false.
     */
    fun setCommands(
        state: RewardState,
        rewardId: String,
        commands: List<String>,
        hasGrants: Boolean = false,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        val kept = commands.filter { it.isNotBlank() }
        if (!keepsContent(entry.items, kept, entry.messages, hasGrants)) {
            return MutationResult(false, Error.CONTENT_REQUIRED)
        }
        entry.commands.clear()
        entry.commands.addAll(kept)
        return MutationResult(true)
    }

    /**
     * Puts the messages of [messages] that are not blank in place of the messages of the reward. When none is left,
     * the change is refused with [Error.CONTENT_REQUIRED] when the reward has no item or command and [hasGrants] is
     * false.
     */
    fun setMessages(
        state: RewardState,
        rewardId: String,
        messages: List<String>,
        hasGrants: Boolean = false,
    ): MutationResult {
        val entry = state.rewards[rewardId] ?: return MutationResult(false, Error.UNKNOWN_REWARD)
        val kept = messages.filter { it.isNotBlank() }
        if (!keepsContent(entry.items, entry.commands, kept, hasGrants)) {
            return MutationResult(false, Error.CONTENT_REQUIRED)
        }
        entry.messages.clear()
        entry.messages.addAll(kept)
        return MutationResult(true)
    }

    /** Whether a reward of [items], [commands] and [messages], with grants when [hasGrants], gives anything. */
    private fun keepsContent(
        items: List<PrizeItem>,
        commands: List<String>,
        messages: List<String>,
        hasGrants: Boolean,
    ): Boolean = items.isNotEmpty() || commands.isNotEmpty() || messages.isNotEmpty() || hasGrants

    /**
     * Writes the prizes of [state] to the `prizes` section of [yaml], the crate file the state was read from.
     *
     * A prize of the file that no entry has as its [RewardEntry.sourceId] is removed, and an entry whose id differs
     * from its source id takes the prize of the file at the source id, comments included, under its new id. Of a
     * prize the file has, only the settings whose value differs from the entry are written, so every other setting,
     * `grants` included, and its comments stay as they are. A prize the file does not have is written in full.
     *
     * With `selection.mode: percent` in [yaml] a prize is written with its `chance` and without a `weight`, and
     * otherwise with its `weight` and without a `chance`.
     */
    fun writeToYaml(state: RewardState, yaml: YamlConfiguration) {
        val percent = SelectionMode.parse(yaml.getString("selection.mode")) == SelectionMode.PERCENT
        val prizes = yaml.getConfigurationSection("prizes") ?: yaml.createSection("prizes")
        val entries = state.rewards.values.sortedBy { it.id }
        val moved = entries.mapNotNull { entry ->
            val sourceId = entry.sourceId?.takeIf { it != entry.id } ?: return@mapNotNull null
            val source = prizes.getConfigurationSection(sourceId) ?: return@mapNotNull null
            val copy = MemoryConfiguration()
            copyInto(source, copy)
            entry.id to Moved(copy, prizes.getComments(sourceId), prizes.getInlineComments(sourceId))
        }.toMap()
        val inPlace = entries.filter { it.sourceId == it.id }.mapTo(HashSet()) { it.id }
        prizes.getKeys(false).filterNot { it in inPlace }.forEach { prizes.set(it, null) }
        entries.forEach { entry ->
            moved[entry.id]?.let { from ->
                copyInto(from.section, prizes.createSection(entry.id))
                prizes.setComments(entry.id, from.comments)
                prizes.setInlineComments(entry.id, from.inlineComments)
            }
            val existing = prizes.getConfigurationSection(entry.id)
            writeEntry(existing ?: prizes.createSection(entry.id), entry, percent, full = existing == null)
        }
    }

    /** The prize at a source id, taken out of the file before its new id is written. */
    private class Moved(
        val section: ConfigurationSection,
        val comments: List<String>,
        val inlineComments: List<String>,
    )

    /**
     * Writes to [section] each setting of [entry] whose value differs from what [section] gives for it, or each
     * setting when [full].
     */
    private fun writeEntry(section: ConfigurationSection, entry: RewardEntry, percent: Boolean, full: Boolean) {
        fun write(key: String, value: Any?, current: Any?) {
            if (full || value != current) section.set(key, value)
        }
        write("name", entry.name, section.getString("name", entry.id))
        write("tier", entry.tier, section.getString("tier"))
        if (percent) {
            section.set("weight", null)
            write("chance", entry.chance, (section.get("chance") as? Number)?.toDouble())
        } else {
            section.set("chance", null)
            write("weight", entry.weight, section.getInt("weight", 0))
        }
        write("broadcast", entry.broadcast, section.getBoolean("broadcast", false))
        write("broadcast-message", entry.broadcastMessage, section.getString("broadcast-message", "").orEmpty())
        if (full || entry.items != currentItems(section)) {
            section.set("items", entry.items.takeIf { it.isNotEmpty() }?.map { serializePrizeItem(it) })
        }
        write("commands", entry.commands, section.getStringList("commands"))
        write("messages", entry.messages, section.getStringList("messages"))
    }

    /** The items [section] gives, or null when it names a custom item that is refused. */
    private fun currentItems(section: ConfigurationSection): List<PrizeItem>? =
        try {
            PrizeItems.parse(section.getList("items"))
        } catch (_: InvalidItemReferenceException) {
            null
        }

    /** Copies every setting of [from] into [to], with the comments of each key. */
    private fun copyInto(from: ConfigurationSection, to: ConfigurationSection) {
        from.getKeys(false).forEach { key ->
            val value = from.get(key)
            if (value is ConfigurationSection) copyInto(value, to.createSection(key)) else to.set(key, value)
            to.setComments(key, from.getComments(key))
            to.setInlineComments(key, from.getInlineComments(key))
        }
    }

    private fun readItems(yaml: YamlConfiguration, path: String): MutableList<PrizeItem> =
        try {
            PrizeItems.parse(yaml.getList(path)).toMutableList()
        } catch (invalid: InvalidItemReferenceException) {
            throw RefusedItemsException(path, invalid)
        }

    private fun Prize.toEntry(): RewardEntry =
        RewardEntry(
            id = id,
            sourceId = id,
            name = name,
            tier = tier,
            weight = weight,
            chance = chance,
            broadcast = broadcast,
            broadcastMessage = broadcastMessage,
            items = items.toMutableList(),
            commands = commands.toMutableList(),
            messages = messages.toMutableList(),
        )

    private fun serializePrizeItem(item: PrizeItem): Any {
        if (
            item.customItem == null &&
            item.ignoredItemId == null &&
            item.serialized == null &&
            item.customModelData.isEmpty() &&
            item.itemModel == null &&
            item.pdc.isEmpty() &&
            item.amount == 1
        ) {
            return item.material
        }
        return linkedMapOf<String, Any?>(
            "material" to item.material,
            "amount" to item.amount,
            "provider" to VANILLA_PROVIDER.takeIf { item.ignoredItemId?.let(CustomItemReference::namesPlugin) == true },
            "item-id" to (item.customItem?.text ?: item.ignoredItemId),
            "serialized" to item.serialized,
            "custom-model-data" to item.customModelData.takeIf { it.isNotEmpty() },
            "item-model" to item.itemModel,
            "pdc" to item.pdc.takeIf { it.isNotEmpty() },
        ).filterValues { it != null }
    }

    private const val VANILLA_PROVIDER = "vanilla"
}
