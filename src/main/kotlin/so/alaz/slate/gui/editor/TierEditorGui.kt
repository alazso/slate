package so.alaz.slate.gui.editor

import org.bukkit.entity.Player
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.TierMutationSupport
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.message.SlateText
import so.alaz.slate.probability.ChanceFormatter
import so.alaz.slate.probability.ProbabilityEngine
import so.alaz.slate.probability.SelectionStructure

class TierEditorGui(
    private val crate: CrateDefinition,
) : SlateGui(GuiTitle.template("Tiers: <crate>", mapOf("crate" to crate.id)), 6) {
    private val draft = TierEditorDraft.fromCrate(crate)

    override suspend fun onBeforeOpen(player: Player) {
        if (!isTieredCrate()) {
            renderNotTieredState()
            return
        }

        val tierIds = draft.state.tiers.keys.sorted()
        tierIds.take(27).forEachIndexed { index, tierId ->
            val tier = draft.state.tiers.getValue(tierId)
            val selected = tierId == draft.selectedTierId
            val stack = ItemStack(if (selected) Material.BOOK else Material.PAPER)
            val rewardsUsingTier = TierMutationSupport.rewardsUsingTier(draft.state, tierId)
            stack.editMeta { meta ->
                val titlePrefix = if (selected) "<green>[Selected]</green> " else ""
                meta.displayName(SlateText.code("$titlePrefix<yellow>$tierId</yellow>"))
                val values = mapOf("name" to OwnerText(tier.displayName))
                meta.lore(
                    listOf(
                        "<gray>Name: <white><name></white></gray>",
                        "<gray>Weight: <white>${tier.weight}</white></gray>",
                        "<gray>Rewards: <white>${rewardsUsingTier.size}</white></gray>",
                        "<dark_gray>Click to select</dark_gray>",
                    ).map { SlateText.code(it, values) },
                )
            }
            slot(index, StaticSlot(stack) { draft.selectedTierId = tierId })
        }

        if (tierIds.isEmpty()) {
            val empty = ItemStack(Material.BOOK)
            empty.editMeta { meta ->
                meta.displayName(SlateText.code("<gray>No tiers configured</gray>"))
                meta.lore(listOf(SlateText.code("<dark_gray>Use Create Tier to add one.</dark_gray>")))
            }
            slot(13, StaticSlot(empty))
        }

        slot(
            27,
            EditorTileFactory.actionTile(
                material = Material.LIME_DYE,
                title = "<green>Create Tier</green>",
                subtitle = "<gray>Add a new tier id</gray>",
            ) { context ->
                val tierId = EditorPromptSupport.promptValue(
                    context,
                    "messages.gui.ask.tier.create",
                    "messages.gui.ask.tier.id_invalid",
                    parse = TierEditorInputParser::parseTierId,
                ) ?: return@actionTile

                val result = draft.createTier(tierId)
                handleMutationResult(context, result, fallbackTierId = tierId) {
                    CommandMessages.raw(context.player, "<green>Added tier '{tier}'.</green>", mapOf("tier" to tierId), withPrefix = true)
                }
            },
        )
        slot(
            28,
            EditorTileFactory.actionTile(
                material = Material.NAME_TAG,
                title = "<yellow>Rename Tier Id</yellow>",
                subtitle = "<gray>${draft.selectedTierId ?: "Select a tier first"}</gray>",
            ) { context ->
                val selectedTierId = requireSelectedTier(context) ?: return@actionTile
                val newTierId = EditorPromptSupport.promptValue(
                    context,
                    "messages.gui.ask.tier.rename",
                    "messages.gui.ask.tier.id_invalid",
                    mapOf("tier" to selectedTierId),
                    initial = selectedTierId,
                    parse = TierEditorInputParser::parseTierId,
                ) ?: return@actionTile
                if (newTierId == selectedTierId) return@actionTile

                val result = draft.renameSelectedTier(newTierId)
                handleMutationResult(context, result, fallbackTierId = selectedTierId) {
                    CommandMessages.raw(
                        context.player,
                        "<green>Renamed tier '{from}' to '{to}'.</green>",
                        mapOf("from" to selectedTierId, "to" to newTierId),
                        withPrefix = true,
                    )
                }
            },
        )
        slot(
            29,
            EditorTileFactory.actionTile(
                material = Material.WRITABLE_BOOK,
                title = "<yellow>Edit Display Name</yellow>",
                subtitle = "<gray><name></gray>",
                values = mapOf("name" to (draft.selectedTier()?.displayName?.let(::OwnerText) ?: "Select a tier first")),
            ) { context ->
                val tierId = requireSelectedTier(context) ?: return@actionTile
                val value = EditorPromptSupport.prompt(
                    context,
                    "messages.gui.ask.tier.name",
                    mapOf("tier" to tierId),
                    initial = draft.selectedTier()?.displayName.orEmpty(),
                ) ?: return@actionTile

                val result = draft.setSelectedTierName(TierEditorInputParser.parseDisplayName(value))
                handleMutationResult(context, result, fallbackTierId = tierId) {
                    CommandMessages.raw(context.player, "<green>Updated display name for '{tier}'.</green>", mapOf("tier" to tierId), withPrefix = true)
                }
            },
        )
        slot(
            30,
            EditorTileFactory.actionTile(
                material = Material.REPEATER,
                title = "<yellow>Edit Weight</yellow>",
                subtitle = "<gray>${draft.selectedTier()?.weight ?: "Select a tier first"}</gray>",
            ) { context ->
                val tierId = requireSelectedTier(context) ?: return@actionTile
                val weight = EditorPromptSupport.promptValue(
                    context,
                    "messages.gui.ask.tier.weight",
                    "messages.gui.ask.tier.weight_invalid",
                    mapOf("tier" to tierId),
                    initial = draft.selectedTier()?.weight?.toString().orEmpty(),
                    parse = TierEditorInputParser::parsePositiveWeight,
                ) ?: return@actionTile

                val result = draft.setSelectedTierWeight(weight)
                handleMutationResult(context, result, fallbackTierId = tierId) {
                    CommandMessages.raw(
                        context.player,
                        "<green>Set tier '{tier}' weight to {weight}.</green>",
                        mapOf("tier" to tierId, "weight" to weight),
                        withPrefix = true,
                    )
                }
            },
        )
        slot(
            31,
            EditorTileFactory.actionTile(
                material = Material.RED_DYE,
                title = "<red>Delete Selected Tier</red>",
                subtitle = "<gray>${draft.selectedTierId ?: "Select a tier first"}</gray>",
            ) { context ->
                val tierId = requireSelectedTier(context) ?: return@actionTile
                val result = draft.deleteSelectedTier()
                handleMutationResult(context, result, fallbackTierId = tierId) {
                    CommandMessages.raw(context.player, "<green>Deleted tier '{tier}'.</green>", mapOf("tier" to tierId), withPrefix = true)
                }
            },
        )

        slot(
            36,
            EditorTileFactory.actionTile(
                material = Material.HOPPER,
                title = "<yellow>Move Reward Here</yellow>",
                subtitle = "<gray>${draft.selectedTierId ?: "Select a tier first"}</gray>",
            ) { context ->
                val tierId = requireSelectedTier(context) ?: return@actionTile
                val rewards = draft.state.rewardTierAssignments.keys
                val values = mapOf("tier" to tierId, "rewards" to rewards.joinToString(", "))
                val rewardId = EditorPromptSupport.promptValue(
                    context,
                    "messages.gui.ask.tier.move_reward",
                    "messages.gui.ask.tier.reward_invalid",
                    values,
                ) { raw -> raw.trim().takeIf { it in rewards } } ?: return@actionTile

                val result = draft.moveRewardToSelectedTier(rewardId)
                handleMutationResult(context, result, fallbackTierId = tierId) {
                    CommandMessages.chat(
                        context.player,
                        MessageKeys.GUI_TIER_EDITOR_REWARD_MOVED,
                        mapOf("reward" to rewardId, "tier" to tierId),
                    )
                }
            },
        )

        slot(32, StaticSlot(buildStateCard()))
        slot(33, StaticSlot(buildProbabilityCard()))
        slot(34, EditorTileFactory.actionTile(Material.EMERALD, "<green>Save Tier Changes</green>", "<gray>Writes tiers.* and prizes.*.tier</gray>") {
            saveDraft(it)
        })

        val refresh = ItemStack(Material.CLOCK)
        refresh.editMeta { meta -> meta.displayName(SlateText.code("<aqua>Refresh</aqua>")) }
        slot(35, StaticSlot(refresh))

        val back = ItemStack(Material.ARROW)
        back.editMeta { meta -> meta.displayName(SlateText.code("<gray>Back</gray>")) }
        slot(48, StaticSlot(back) { context -> EditorNavigationSupport.openGui(context, CrateEditorGui(crate)) })

        val close = ItemStack(Material.BARRIER)
        close.editMeta { meta -> meta.displayName(SlateText.code("<red>Close</red>")) }
        slot(49, StaticSlot(close) { it.session.closeRequested = true })
        fillEmptySlots { EditorBackgroundSupport.fillerSlot() }
    }

    private fun isTieredCrate(): Boolean =
        crate.selection.structure == SelectionStructure.TIERS

    private fun renderNotTieredState() {
        val unsupported = ItemStack(Material.BARRIER)
        unsupported.editMeta { meta ->
            meta.displayName(SlateText.code("<red>Tier Editing Unavailable</red>"))
            meta.lore(
                listOf(
                    "<gray>This crate is configured as:</gray>",
                    "<white>${crate.selection.structure.name}</white>",
                    "<dark_gray>Set selection.structure: TIERS to enable this editor.</dark_gray>",
                ).map { SlateText.code(it) },
            )
        }
        slot(13, StaticSlot(unsupported))

        val back = ItemStack(Material.ARROW)
        back.editMeta { meta -> meta.displayName(SlateText.code("<gray>Back</gray>")) }
        slot(48, StaticSlot(back) { context -> EditorNavigationSupport.openGui(context, CrateEditorGui(crate)) })

        val close = ItemStack(Material.BARRIER)
        close.editMeta { meta -> meta.displayName(SlateText.code("<red>Close</red>")) }
        slot(49, StaticSlot(close) { it.session.closeRequested = true })
        fillEmptySlots { EditorBackgroundSupport.fillerSlot() }
    }

    private fun buildStateCard(): ItemStack {
        val selected = draft.selectedTier()
        val values = mapOf("name" to (selected?.displayName?.let(::OwnerText) ?: "-"))
        val card = ItemStack(Material.WRITABLE_BOOK)
        card.editMeta { meta ->
            meta.displayName(SlateText.code("<gold>Tier Editor State</gold>"))
            meta.lore(
                listOf(
                    "<gray>Dirty: <white>${draft.dirty}</white></gray>",
                    "<gray>Selected: <white>${draft.selectedTierId ?: "none"}</white></gray>",
                    "<gray>Name: <white><name></white></gray>",
                    "<gray>Weight: <white>${selected?.weight ?: "-"}</white></gray>",
                    "<gray>Reward refs: <white>${draft.rewardsUsingSelectedTier().size}</white></gray>",
                ).map { SlateText.code(it, values) },
            )
        }
        return card
    }

    private fun buildProbabilityCard(): ItemStack {
        val card = ItemStack(Material.COMPASS)
        val tierId = draft.selectedTierId
        val chanceText = if (tierId != null && crate.tiers.containsKey(tierId)) {
            val table = ProbabilityEngine().buildTable(crate)
            val tierRows = table.rows.filter { it.tierId == tierId }
            ChanceFormatter.percent(tierRows.firstOrNull()?.tierChance ?: 0.0)
        } else {
            "n/a"
        }
        card.editMeta { meta ->
            meta.displayName(SlateText.code("<aqua>Runtime Probability Snapshot</aqua>"))
            meta.lore(
                listOf(
                    "<gray>Selected tier: <white>${tierId ?: "none"}</white></gray>",
                    "<gray>Effective chance: <white>$chanceText</white></gray>",
                    "<dark_gray>Reflects currently loaded crate until save/reload.</dark_gray>",
                ).map { SlateText.code(it) },
            )
        }
        return card
    }

    private fun requireSelectedTier(context: GuiClickContext): String? {
        val tierId = draft.selectedTierId
        if (tierId == null) {
            CommandMessages.raw(context.player, "<red>Select a tier first.</red>", withPrefix = true)
        }
        return tierId
    }

    private fun handleMutationResult(
        context: GuiClickContext,
        result: TierMutationSupport.MutationResult,
        fallbackTierId: String,
        onSuccess: () -> Unit,
    ) {
        if (result.success) {
            onSuccess()
            return
        }
        when (result.error) {
            TierMutationSupport.Error.UNKNOWN_TIER -> {
                CommandMessages.raw(context.player, "<red>Unknown tier '{tier}'.</red>", mapOf("tier" to fallbackTierId), withPrefix = true)
            }
            TierMutationSupport.Error.TIER_ALREADY_EXISTS -> {
                CommandMessages.raw(context.player, "<red>Tier already exists.</red>", withPrefix = true)
            }
            TierMutationSupport.Error.TIER_REFERENCED -> {
                val refs = result.referencedRewards.joinToString(", ")
                CommandMessages.raw(
                    context.player,
                    "<red>Cannot delete tier '{tier}'; rewards reference it: {refs}</red>",
                    mapOf("tier" to fallbackTierId, "refs" to refs),
                    withPrefix = true,
                )
            }
            TierMutationSupport.Error.INVALID_WEIGHT -> {
                CommandMessages.raw(context.player, "<red>Weight must be positive.</red>", withPrefix = true)
            }
            TierMutationSupport.Error.INVALID_TIER_ID -> {
                CommandMessages.raw(context.player, "<red>Tier id format is invalid.</red>", withPrefix = true)
            }
            TierMutationSupport.Error.UNKNOWN_REWARD, null -> {
                CommandMessages.raw(context.player, "<red>Tier edit failed.</red>", withPrefix = true)
            }
        }
    }

    private suspend fun saveDraft(context: GuiClickContext) {
        if (!isTieredCrate()) {
            CommandMessages.raw(
                context.player,
                "<red>Crate '{crate}' is not configured for tiered selection.</red>",
                mapOf("crate" to crate.id),
                withPrefix = true,
            )
            return
        }
        val loaded = EditorCrateAccess.edit(crate.id, crate)
        if (loaded == null) {
            CommandMessages.raw(context.player, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crate.id), withPrefix = true)
            return
        }
        val mutability = EditorCrateAccess.mutability(loaded.crate)
        if (!mutability.allowed) {
            CommandMessages.raw(context.player, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")), withPrefix = true)
            return
        }
        if (!draft.dirty) {
            CommandMessages.raw(context.player, "<gray>No tier changes to save.</gray>", withPrefix = true)
            return
        }

        draft.writeToYaml(loaded.yaml)
        if (!EditorCrateAccess.save(context.player, loaded) { TierEditorGui(it) }) return
        val refreshed = EditorCrateAccess.findCrate(crate.id)
        if (refreshed != null) {
            EditorNavigationSupport.openGui(context, TierEditorGui(refreshed))
            CommandMessages.raw(context.player, "<green>Saved tier settings for '{crate}'.</green>", mapOf("crate" to crate.id), withPrefix = true)
        } else {
            CommandMessages.raw(context.player, "<red>Saved, but crate could not be reloaded into runtime.</red>", withPrefix = true)
        }
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (!session.closeRequested) {
            rebuild(context.player)
        }
    }
}

