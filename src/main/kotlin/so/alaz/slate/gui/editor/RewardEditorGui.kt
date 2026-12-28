package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.RewardMutationSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.economy.MoneyAmounts
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.GuiText
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.visualStackForPrizeItem
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.probability.SelectionStructure
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ItemBuilder

/**
 * Reward Editor.
 *
 * 5-row layout:
 *   - Row 0 (slot 4): prize header
 *   - Row 1: NAME(9), TIER(10), WEIGHT(11), CHANCE(12), BROADCAST(14)
 *   - Row 2: separator, with PREVIOUS(18), PAGE(22) and NEXT(26) of the parts in row 3
 *   - Row 3 (27-35): a page of the reward's parts: its items, then its commands, its messages and its currency grants
 *   - Row 4: ADD-ITEM(36), ADD-CMD(37), ADD-MSG(38), ADD-GRANT(39), BACK(40), DELETE(43), SAVE(44)
 *
 * Uses an in-memory draft (`RewardEditorDraft`) so all mutations are previewed before Save
 * writes through to YAML and reloads the crate. With [newRewardId] the draft starts with a new reward of that id,
 * selected, which Save writes.
 */
class RewardEditorGui(
    private val crate: CrateDefinition,
    selectedRewardId: String? = null,
    newRewardId: String? = null,
) : SlateGui(
    title = GuiTitle.message(MessageKeys.GUI_REWARD_EDITOR_TITLE, mapOf("crate" to crate.id)),
    rows = 5,
) {
    private val draft: RewardEditorDraft = RewardEditorDraft.fromCrate(crate, selectedRewardId)
    private var partsPage: Int = 0
    private var pagedRewardId: String? = null

    init {
        if (newRewardId != null) draft.createReward(newRewardId)
    }

    override suspend fun onBeforeOpen(player: Player) {
        val border = StaticSlot(blank())
        for (i in 18..26) slot(i, border)

        val reward = draft.selectedReward()
        if (reward == null) {
            slot(22, emptyTile("No rewards configured."))
            slot(40, backTile())
            slot(36, addRewardTile())
            return
        }

        slot(4, headerTile(reward))
        slot(9, fieldTile(Material.NAME_TAG, "Name", OwnerText(reward.name)) { promptName(it) })
        slot(10, fieldTile(Material.PAPER, "Tier", reward.tier ?: "none") { promptTier(it) })
        slot(11, fieldTile(Material.IRON_INGOT, "Weight", reward.weight.toString()) { promptWeight(it) })
        slot(12, fieldTile(Material.CLOCK, "Chance", reward.chance?.let { "${it}%" } ?: "(auto)") { promptChance(it) })
        slot(14, fieldTile(if (reward.broadcast) Material.BELL else Material.GRAY_DYE, "Broadcast", reward.broadcast.toString()) { toggleBroadcast(it) })

        renderParts(reward)
        renderRow4()
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (session.closeRequested) return
        rebuild(context.player)
    }

    private fun headerTile(reward: RewardMutationSupport.RewardEntry): StaticSlot {
        val stack = reward.items.firstOrNull()?.let { ItemFactory.visualStackForPrizeItem(it, Material.PAPER) }
            ?: ItemStack(Material.PAPER)
        val placeholders = mapOf(
            "id" to reward.id,
            "name" to OwnerText(reward.name),
            "tier" to (reward.tier ?: "none"),
            "weight" to reward.weight,
            "items" to reward.items.size,
            "commands" to reward.commands.size,
            "messages" to reward.messages.size,
            "dirty" to draft.dirty,
        )
        stack.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_REWARD_EDITOR_HEADER_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_REWARD_EDITOR_HEADER_LORE, placeholders))
        }
        return StaticSlot(stack)
    }

    private fun renderParts(reward: RewardMutationSupport.RewardEntry) {
        if (reward.id != pagedRewardId) {
            pagedRewardId = reward.id
            partsPage = 0
        }
        val parts = draft.selectedParts()
        val totalPages = ((parts.size + PART_SLOTS.size - 1) / PART_SLOTS.size).coerceAtLeast(1)
        partsPage = partsPage.coerceIn(0, totalPages - 1)
        for ((i, part) in parts.drop(partsPage * PART_SLOTS.size).take(PART_SLOTS.size).withIndex()) {
            val tile = when (part) {
                is RewardPart.Item -> itemTile(part.item, part.index)
                is RewardPart.Command -> commandTile(part.command, part.index)
                is RewardPart.Message -> messageTile(part.message, part.index)
                is RewardPart.Grant -> grantTile(reward, part.grant, part.index)
            }
            slot(PART_SLOTS[i], tile)
        }
        slot(18, previousPageTile())
        slot(22, pageIndicatorTile(totalPages, parts.size))
        slot(26, nextPageTile(totalPages))
    }

    private fun renderRow4() {
        slot(36, actionTile(Material.LIME_DYE, "Add Item (from hand)", "messages.gui.reward_editor.add_item_lore") { addItemFromHand(it) })
        slot(37, actionTile(Material.COMMAND_BLOCK, "Add Command", "messages.gui.reward_editor.add_command_lore") { addCommand(it) })
        slot(38, actionTile(Material.PAPER, "Add Message", "messages.gui.reward_editor.add_message_lore") { addMessage(it) })
        slot(39, actionTile(Material.GOLD_INGOT, "Add Grant", "messages.gui.reward_editor.add_grant_lore") { addGrant(it) })
        slot(40, backTile())
        slot(43, actionTile(Material.RED_WOOL, "Delete Reward", "messages.gui.reward_editor.delete_lore") { confirmDelete(it) })
        slot(44, actionTile(Material.LIME_WOOL, "Save", "messages.gui.reward_editor.save_lore") { saveDraft(it) })
    }

    private suspend fun promptName(context: GuiClickContext) {
        val value = EditorPromptSupport.prompt(
            context,
            "messages.gui.ask.reward.name",
            initial = draft.selectedReward()?.name.orEmpty(),
        ) ?: return
        applyMutation(context, draft.setSelectedName(value))
    }

    /**
     * Asks for a tier of the crate to put the selected reward in, and refuses any other answer, a blank one included,
     * since every reward of a tiered crate has a tier. On a crate that is not tiered, refuses without asking.
     */
    private suspend fun promptTier(context: GuiClickContext) {
        if (crate.selection.structure != SelectionStructure.TIERS) {
            applyMutation(context, RewardMutationSupport.MutationResult(false, RewardMutationSupport.Error.INVALID_MODE))
            return
        }
        val tiers = crate.tiers.keys
        val values = mapOf("tiers" to tiers.joinToString(", "))
        val value = EditorPromptSupport.prompt(
            context,
            "messages.gui.ask.reward.tier",
            values,
            initial = draft.selectedReward()?.tier.orEmpty(),
        ) { answer ->
            if (answer.trim() in tiers) null else EditorPromptSupport.reason("messages.gui.ask.reward.tier_invalid", values)
        } ?: return
        applyMutation(context, draft.setSelectedTier(value.trim()))
    }

    private suspend fun promptWeight(context: GuiClickContext) {
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.reward.weight",
            "messages.gui.ask.reward.weight_invalid",
            initial = draft.selectedReward()?.weight?.toString().orEmpty(),
        ) { raw -> raw.trim().toIntOrNull()?.takeIf { it > 0 } } ?: return
        applyMutation(context, draft.setSelectedWeight(parsed))
    }

    private suspend fun promptChance(context: GuiClickContext) {
        val parsed = EditorPromptSupport.promptValue(
            context,
            "messages.gui.ask.reward.chance",
            "messages.gui.ask.reward.chance_invalid",
            initial = draft.selectedReward()?.chance?.toString().orEmpty(),
            check = { if (it > 0.0 && it <= 100.0) null else "messages.gui.ask.reward.chance_range" },
        ) { it.trim().toDoubleOrNull() } ?: return
        applyMutation(context, draft.setSelectedChance(parsed))
    }

    private suspend fun toggleBroadcast(context: GuiClickContext) {
        val current = draft.selectedReward()?.broadcast ?: false
        applyMutation(context, draft.setSelectedBroadcast(!current))
    }

    private suspend fun addItemFromHand(context: GuiClickContext) {
        val held = heldItem(context) ?: return
        val existing = draft.selectedReward()?.items ?: emptyList()
        applyMutation(context, draft.setSelectedItems(existing + held))
    }

    private suspend fun replaceItemFromHand(context: GuiClickContext, index: Int) {
        val held = heldItem(context) ?: return
        applyMutation(context, draft.setSelectedItemAt(index, held))
    }

    /**
     * The item in the main hand of the clicking player, read on the player's thread, or null after telling the player
     * to hold one when the hand is empty.
     */
    private suspend fun heldItem(context: GuiClickContext): PrizeItem? {
        val dispatcher = SlateAPI.scheduler() ?: return null
        val held = try {
            dispatcher.runForPlayer(context.player) { context.player.inventory.itemInMainHand.clone() }
        } catch (_: EntityUnavailableException) {
            return null
        }
        if (held.isEmpty) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Hold an item in your main hand first.</red>", withPrefix = true)
            return null
        }
        return PrizeItem(serialized = ItemBuilder.serialize(held))
    }

    private suspend fun addCommand(context: GuiClickContext) {
        val value = EditorPromptSupport.prompt(context, "messages.gui.ask.reward.add_command") ?: return
        val existing = draft.selectedReward()?.commands ?: emptyList()
        applyMutation(context, draft.setSelectedCommands(existing + value.trim()))
    }

    private suspend fun addMessage(context: GuiClickContext) {
        val value = EditorPromptSupport.prompt(context, "messages.gui.ask.reward.add_message") ?: return
        val existing = draft.selectedReward()?.messages ?: emptyList()
        applyMutation(context, draft.setSelectedMessages(existing + value))
    }

    private suspend fun editCommand(context: GuiClickContext, index: Int) {
        val value = EditorPromptSupport.prompt(
            context,
            MessageKeys.GUI_REWARD_EDITOR_EDIT_COMMAND_PROMPT,
            initial = draft.selectedReward()?.commands?.getOrNull(index).orEmpty(),
        ) ?: return
        applyMutation(context, draft.setSelectedCommandAt(index, value.trim()))
    }

    private suspend fun editMessage(context: GuiClickContext, index: Int) {
        val value = EditorPromptSupport.prompt(
            context,
            MessageKeys.GUI_REWARD_EDITOR_EDIT_MESSAGE_PROMPT,
            initial = draft.selectedReward()?.messages?.getOrNull(index).orEmpty(),
        ) ?: return
        applyMutation(context, draft.setSelectedMessageAt(index, value))
    }

    private suspend fun addGrant(context: GuiClickContext) {
        GuiSounds.denied(context.player)
        CommandMessages.raw(
            context.player,
            "<yellow>Currency grants are configured via the YAML <gray>prizes.{id}.grants:</gray> list. Edit the file directly.</yellow>",
            mapOf("id" to draft.selectedReward()?.let { it.sourceId ?: it.id }.orEmpty()),
            withPrefix = true,
        )
    }

    private suspend fun confirmDelete(context: GuiClickContext) {
        if (context.clickType != ClickType.SHIFT_LEFT && context.clickType != ClickType.SHIFT_RIGHT) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<yellow>Shift-click to confirm deletion.</yellow>", withPrefix = true)
            return
        }
        applyMutation(context, draft.deleteSelectedReward())
    }

    private suspend fun saveDraft(context: GuiClickContext) {
        val loaded = EditorCrateAccess.edit(crate.id, crate)
        if (loaded == null) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Crate file is missing.</red>", withPrefix = true)
            return
        }
        val mutability = EditorCrateAccess.mutability(loaded.crate)
        if (!mutability.allowed) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "Crate is immutable.")), withPrefix = true)
            return
        }
        if (!draft.dirty) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<gray>Nothing to save.</gray>", withPrefix = true)
            return
        }
        draft.writeToYaml(loaded.yaml)
        val selected = draft.selectedRewardId
        if (!EditorCrateAccess.save(context.player, loaded) { reopen(it, selected) }) return
        GuiSounds.success(context.player)
        SlateAPI.messages()?.sendActionBar(context.player, MessageKeys.GUI_REWARD_EDITOR_SAVE_OK, mapOf("crate" to crate.id))
        val refreshed = EditorCrateAccess.findCrate(crate.id)
        if (refreshed != null) {
            EditorNavigationSupport.openGui(context, RewardEditorGui(refreshed, draft.selectedRewardId))
        }
    }

    private suspend fun addRewardTile(): StaticSlot = actionTile(Material.LIME_DYE, "Add Reward", "messages.gui.reward_editor.add_reward_lore") { context ->
        val rewardId = askRewardId(context, draft.state.rewards.keys) ?: return@actionTile
        applyMutation(context, draft.createReward(rewardId))
    }

    private fun blank(): ItemStack {
        val item = ItemStack(Material.GRAY_STAINED_GLASS_PANE)
        item.editMeta { meta -> meta.displayName(net.kyori.adventure.text.Component.empty()) }
        return item
    }

    private fun fieldTile(material: Material, label: String, value: Any, action: suspend (GuiClickContext) -> Unit): StaticSlot {
        val item = ItemStack(material)
        val placeholders = mapOf("label" to label, "value" to value)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_FIELD_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_FIELD_LORE, placeholders))
        }
        return StaticSlot(item) { ctx -> action(ctx) }
    }

    private fun actionTile(material: Material, label: String, loreKey: String, action: suspend (GuiClickContext) -> Unit): StaticSlot {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_REWARD_EDITOR_ACTION_NAME, mapOf("label" to label)))
            meta.lore(GuiText.lore(loreKey))
        }
        return StaticSlot(item) { ctx -> action(ctx) }
    }

    private fun itemTile(prizeItem: PrizeItem, index: Int): StaticSlot {
        val stack = ItemFactory.visualStackForPrizeItem(prizeItem, Material.CHEST)
        stack.editMeta { meta ->
            meta.lore(GuiText.lore(MessageKeys.GUI_REWARD_EDITOR_ITEM_LORE, mapOf("index" to index)))
        }
        return StaticSlot(stack) { ctx ->
            when (ctx.clickType) {
                ClickType.SHIFT_RIGHT -> applyMutation(ctx, draft.setSelectedItemAt(index, null))
                ClickType.LEFT -> replaceItemFromHand(ctx, index)
                else -> Unit
            }
        }
    }

    private fun commandTile(command: String, index: Int): StaticSlot {
        val item = ItemStack(Material.COMMAND_BLOCK)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_REWARD_EDITOR_COMMAND_NAME, mapOf("command" to command)))
            meta.lore(GuiText.lore(MessageKeys.GUI_REWARD_EDITOR_COMMAND_LORE, mapOf("index" to index)))
        }
        return StaticSlot(item) { ctx ->
            when (ctx.clickType) {
                ClickType.SHIFT_RIGHT -> applyMutation(ctx, draft.setSelectedCommandAt(index, null))
                ClickType.LEFT -> editCommand(ctx, index)
                else -> Unit
            }
        }
    }

    private fun messageTile(message: String, index: Int): StaticSlot {
        val item = ItemStack(Material.PAPER)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_REWARD_EDITOR_MESSAGE_NAME, mapOf("message" to OwnerText(message))))
            meta.lore(GuiText.lore(MessageKeys.GUI_REWARD_EDITOR_MESSAGE_LORE, mapOf("index" to index)))
        }
        return StaticSlot(item) { ctx ->
            when (ctx.clickType) {
                ClickType.SHIFT_RIGHT -> applyMutation(ctx, draft.setSelectedMessageAt(index, null))
                ClickType.LEFT -> editMessage(ctx, index)
                else -> Unit
            }
        }
    }

    private fun grantTile(reward: RewardMutationSupport.RewardEntry, grant: PrizeGrant, index: Int): StaticSlot {
        val item = ItemStack(Material.GOLD_NUGGET)
        val amount = when (grant) {
            is PrizeGrant.CurrencyGrant -> MoneyAmounts.format(SlateAPI.economy(), grant.amount)
        }
        val placeholders = mapOf("amount" to amount, "index" to index, "id" to (reward.sourceId ?: reward.id))
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_REWARD_EDITOR_GRANT_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_REWARD_EDITOR_GRANT_LORE, placeholders))
        }
        return StaticSlot(item)
    }

    private fun previousPageTile(): StaticSlot {
        val item = ItemStack(if (partsPage > 0) Material.ARROW else Material.GRAY_DYE)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_PREV_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_PREV_LORE))
        }
        return StaticSlot(item) { ctx ->
            if (partsPage > 0) {
                partsPage -= 1
                GuiSounds.pageTurn(ctx.player)
            } else {
                GuiSounds.denied(ctx.player)
            }
        }
    }

    private fun nextPageTile(totalPages: Int): StaticSlot {
        val item = ItemStack(if (partsPage + 1 < totalPages) Material.ARROW else Material.GRAY_DYE)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_NEXT_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_NEXT_LORE))
        }
        return StaticSlot(item) { ctx ->
            if (partsPage + 1 < totalPages) {
                partsPage += 1
                GuiSounds.pageTurn(ctx.player)
            } else {
                GuiSounds.denied(ctx.player)
            }
        }
    }

    private fun pageIndicatorTile(totalPages: Int, count: Int): StaticSlot {
        val item = ItemStack(Material.PAPER)
        val placeholders = mapOf("page" to (partsPage + 1), "total" to totalPages, "count" to count)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_PAGE_INDICATOR_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_PAGE_INDICATOR_LORE, placeholders))
        }
        return StaticSlot(item)
    }

    private fun emptyTile(text: String): StaticSlot {
        val item = ItemStack(Material.BARRIER)
        item.editMeta { meta -> meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_EMPTY_NAME, mapOf("text" to text))) }
        return StaticSlot(item)
    }

    private fun backTile(): StaticSlot {
        val item = ItemStack(Material.ARROW)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_BACK_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_BACK_LORE))
        }
        return StaticSlot(item) { ctx ->
            GuiSounds.navigate(ctx.player)
            EditorNavigationSupport.openGui(ctx, CrateEditorGui(crate, CrateEditorGui.Tab.REWARDS))
        }
    }

    private fun applyMutation(context: GuiClickContext, result: RewardMutationSupport.MutationResult) {
        if (result.success) {
            GuiSounds.click(context.player)
            return
        }
        GuiSounds.denied(context.player)
        val message = when (result.error) {
            RewardMutationSupport.Error.UNKNOWN_REWARD -> "Unknown reward."
            RewardMutationSupport.Error.REWARD_ALREADY_EXISTS -> "Reward id already exists."
            RewardMutationSupport.Error.INVALID_REWARD_ID -> "Invalid reward id."
            RewardMutationSupport.Error.INVALID_WEIGHT -> "Weight must be positive."
            RewardMutationSupport.Error.INVALID_CHANCE -> "Chance must be between 0 and 100."
            RewardMutationSupport.Error.INVALID_MODE -> "Field not valid for current selection mode."
            RewardMutationSupport.Error.INVALID_TIER -> "Unknown tier."
            RewardMutationSupport.Error.CONTENT_REQUIRED ->
                "A reward needs at least one item, command, message or currency grant."
            null -> "Reward edit failed."
        }
        CommandMessages.raw(context.player, "<red>{error}</red>", mapOf("error" to message), withPrefix = true)
    }

    companion object {
        private val PART_SLOTS = (27..35).toList()
        private val REWARD_ID = Regex("^[A-Za-z0-9_-]+$")

        /**
         * The menu a save of the reward [selected] opens for [crate], the crate in effect after the save: the reward
         * editor on [selected], or on the first reward of [crate] when [crate] has no reward [selected], or the
         * Rewards tab of the crate editor when [crate] has no reward.
         */
        internal fun reopen(crate: CrateDefinition, selected: String?): SlateGui =
            if (crate.prizes.isEmpty()) {
                CrateEditorGui(crate, CrateEditorGui.Tab.REWARDS)
            } else {
                RewardEditorGui(crate, selected)
            }

        /**
         * Asks the player of [context] for the id of a new reward: letters, digits, `_` and `-`, and none of [taken].
         * Gives the id, or null when the ask ended without one.
         */
        internal suspend fun askRewardId(context: GuiClickContext, taken: Set<String>): String? =
            EditorPromptSupport.promptValue(
                context,
                "messages.gui.ask.reward.id",
                "messages.gui.ask.reward.id_invalid",
                check = { if (it in taken) "messages.gui.ask.reward.id_taken" else null },
            ) { raw -> raw.trim().takeIf(REWARD_ID::matches) }
    }
}
