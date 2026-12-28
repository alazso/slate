package so.alaz.slate.gui.editor

import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.command.sub.RewardMutationSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem

/** An item, command, message or currency grant of a reward, at [index] of its list. */
internal sealed interface RewardPart {
    val index: Int

    data class Item(override val index: Int, val item: PrizeItem) : RewardPart

    data class Command(override val index: Int, val command: String) : RewardPart

    data class Message(override val index: Int, val message: String) : RewardPart

    /** A grant of the crate file, which the editor shows and saving keeps. */
    data class Grant(override val index: Int, val grant: PrizeGrant) : RewardPart
}

internal data class RewardEditorDraft(
    val crate: CrateDefinition,
    val state: RewardMutationSupport.RewardState,
    var selectedRewardId: String?,
    var dirty: Boolean,
) {
    companion object {
        /**
         * A draft of the rewards of [crate] with [selectedRewardId] selected, or the first reward of [crate] when
         * [selectedRewardId] is null or names no reward of [crate], such as a new reward that a reload from disk
         * dropped.
         */
        fun fromCrate(crate: CrateDefinition, selectedRewardId: String? = null): RewardEditorDraft {
            val state = RewardMutationSupport.fromCrate(crate)
            return RewardEditorDraft(
                crate = crate,
                state = state,
                selectedRewardId = selectedRewardId?.takeIf(state.rewards::containsKey) ?: state.rewards.keys.firstOrNull(),
                dirty = false,
            )
        }
    }

    fun selectedReward(): RewardMutationSupport.RewardEntry? =
        selectedRewardId?.let(state.rewards::get)

    fun createReward(rewardId: String): RewardMutationSupport.MutationResult {
        val result = RewardMutationSupport.createReward(state, crate, rewardId)
        if (result.success) {
            selectedRewardId = rewardId
            dirty = true
        }
        return result
    }

    fun deleteSelectedReward(): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(
            success = false,
            error = RewardMutationSupport.Error.UNKNOWN_REWARD,
        )
        val result = RewardMutationSupport.deleteReward(state, rewardId)
        if (result.success) {
            selectedRewardId = state.rewards.keys.firstOrNull()
            dirty = true
        }
        return result
    }

    fun renameSelectedReward(newRewardId: String): RewardMutationSupport.MutationResult {
        val oldRewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(
            success = false,
            error = RewardMutationSupport.Error.UNKNOWN_REWARD,
        )
        val result = RewardMutationSupport.renameReward(state, oldRewardId, newRewardId)
        if (result.success) {
            selectedRewardId = newRewardId
            dirty = true
        }
        return result
    }

    fun setSelectedName(value: String): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setRewardName(state, rewardId, value)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedTier(value: String): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setRewardTier(state, crate, rewardId, value)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedWeight(value: Int): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setRewardWeight(state, crate, rewardId, value)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedChance(value: Double): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setRewardChance(state, crate, rewardId, value)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedBroadcast(enabled: Boolean): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setBroadcast(state, rewardId, enabled)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedBroadcastMessage(value: String): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setBroadcastMessage(state, rewardId, value)
        if (result.success) dirty = true
        return result
    }

    fun setSelectedItems(items: List<PrizeItem>): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result = RewardMutationSupport.setItems(state, rewardId, items, hasGrants = selectedGrants().isNotEmpty())
        if (result.success) dirty = true
        return result
    }

    fun setSelectedCommands(commands: List<String>): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result =
            RewardMutationSupport.setCommands(state, rewardId, commands, hasGrants = selectedGrants().isNotEmpty())
        if (result.success) dirty = true
        return result
    }

    fun setSelectedMessages(messages: List<String>): RewardMutationSupport.MutationResult {
        val rewardId = selectedRewardId ?: return RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)
        val result =
            RewardMutationSupport.setMessages(state, rewardId, messages, hasGrants = selectedGrants().isNotEmpty())
        if (result.success) dirty = true
        return result
    }

    /**
     * Every item, command and message of the selected reward, in that order, then the currency grants the crate file
     * gives the prize the reward was read as. Empty when no reward is selected.
     */
    fun selectedParts(): List<RewardPart> {
        val reward = selectedReward() ?: return emptyList()
        return reward.items.mapIndexed(RewardPart::Item) +
            reward.commands.mapIndexed(RewardPart::Command) +
            reward.messages.mapIndexed(RewardPart::Message) +
            selectedGrants().mapIndexed(RewardPart::Grant)
    }

    /** The currency grants the crate file gives the prize the selected reward was read as. */
    private fun selectedGrants(): List<PrizeGrant> =
        selectedReward()
            ?.sourceId
            ?.let { sourceId -> crate.prizes.firstOrNull { it.id == sourceId } }
            ?.grants
            .orEmpty()

    /** Puts [item] in place of the item at [index] of the selected reward, or removes that item when [item] is null. */
    fun setSelectedItemAt(index: Int, item: PrizeItem?): RewardMutationSupport.MutationResult {
        val items = selectedReward()?.items?.toMutableList() ?: return unknownReward()
        if (index !in items.indices) return RewardMutationSupport.MutationResult(false)
        if (item == null) items.removeAt(index) else items[index] = item
        return setSelectedItems(items)
    }

    /**
     * Puts [command] in place of the command at [index] of the selected reward, or removes that command when
     * [command] is null or blank.
     */
    fun setSelectedCommandAt(index: Int, command: String?): RewardMutationSupport.MutationResult {
        val commands = selectedReward()?.commands?.toMutableList() ?: return unknownReward()
        if (index !in commands.indices) return RewardMutationSupport.MutationResult(false)
        if (command.isNullOrBlank()) commands.removeAt(index) else commands[index] = command
        return setSelectedCommands(commands)
    }

    /**
     * Puts [message] in place of the message at [index] of the selected reward, or removes that message when
     * [message] is null or blank.
     */
    fun setSelectedMessageAt(index: Int, message: String?): RewardMutationSupport.MutationResult {
        val messages = selectedReward()?.messages?.toMutableList() ?: return unknownReward()
        if (index !in messages.indices) return RewardMutationSupport.MutationResult(false)
        if (message.isNullOrBlank()) messages.removeAt(index) else messages[index] = message
        return setSelectedMessages(messages)
    }

    private fun unknownReward(): RewardMutationSupport.MutationResult =
        RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.UNKNOWN_REWARD)

    fun writeToYaml(yaml: YamlConfiguration) {
        RewardMutationSupport.writeToYaml(state, yaml)
    }
}
