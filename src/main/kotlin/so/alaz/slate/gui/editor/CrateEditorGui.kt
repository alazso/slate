package so.alaz.slate.gui.editor

import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CratePreviewConfig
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

/**
 * Crate Editor.
 *
 * 6-row layout:
 *   - Row 0 (slot 4): crate header, which opens the Info tab
 *   - Row 1 (slots 9..17): tab bar (active tab gets glint)
 *   - Row 2 (slots 18..26): separator
 *   - Rows 3..4 (slots 27..44): tab content (varies per tab)
 *   - Row 5 (slots 45..53): Simulate / Chances / Saved / Reload from Disk / Back
 *
 * Each field writes the crate file through `CrateWriter` when it is set, which reloads the crate, so the editor holds
 * no change that is not saved.
 */
class CrateEditorGui(
    crate: CrateDefinition,
    private var activeTab: Tab = Tab.GENERAL,
    private var costsPage: Int = 0,
    private var rewardsPage: Int = 0,
    private var tiersPage: Int = 0,
) : SlateGui(
    title = GuiTitle.message(
        MessageKeys.GUI_EDITOR_TITLE,
        mapOf("crate" to OwnerText(crate.name), "name" to OwnerText(crate.name)),
    ),
    rows = 6,
) {
    private val crateId: String = crate.id

    override suspend fun onBeforeOpen(player: Player) {
        val crate = SlateAPI.crateManager()?.byId(crateId) ?: return renderMissing()
        val border = StaticSlot(blank())
        for (i in 18..26) slot(i, border)

        slot(4, headerTile(crate))
        renderTabBar(crate)
        renderActiveTab(crate)
        renderBottomBar(crate)
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (session.closeRequested) return
        rebuild(context.player)
    }

    private fun renderMissing() {
        val item = ItemStack(Material.BARRIER)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId)))
        }
        slot(22, StaticSlot(item))
    }

    private fun headerTile(crate: CrateDefinition): StaticSlot {
        val item = ItemStack(crate.keyDefinition.material)
        val placeholders = headerPlaceholders(crate)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_HEADER_NAME, placeholders))
            meta.lore(
                GuiText.lore(MessageKeys.GUI_EDITOR_HEADER_LORE, placeholders) +
                    GuiText.lore(MessageKeys.GUI_EDITOR_HEADER_INFO, placeholders),
            )
            meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ATTRIBUTES)
            if (activeTab == Tab.INFO) {
                meta.addEnchant(org.bukkit.enchantments.Enchantment.UNBREAKING, 1, true)
                meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ENCHANTS)
            }
        }
        return StaticSlot(item) { context ->
            if (activeTab != Tab.INFO) {
                activeTab = Tab.INFO
                GuiSounds.click(context.player)
            }
        }
    }

    private fun headerPlaceholders(crate: CrateDefinition) = mapOf(
        "name" to OwnerText(crate.name),
        "id" to crate.id,
        "state" to crate.lifecycle.state.name,
        "tiers" to crate.tiers.size,
        "rewards" to crate.prizes.size,
        "costs" to crate.costs.size,
    )

    private fun renderTabBar(crate: CrateDefinition) {
        Tab.entries.filter { it != Tab.INFO }.forEachIndexed { index, tab ->
            slot(9 + index, tabTile(tab))
        }
    }

    private fun tabTile(tab: Tab): StaticSlot {
        val item = ItemStack(tab.material)
        val active = tab == activeTab
        val placeholders = mapOf("tab" to tab.label)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(tab.nameKey ?: MessageKeys.GUI_EDITOR_TAB_NAME, placeholders))
            meta.lore(
                tab.loreKey?.let { GuiText.lore(it, placeholders) }.orEmpty() +
                    GuiText.lore(MessageKeys.GUI_EDITOR_TAB_LORE, placeholders),
            )
            if (active) {
                meta.addEnchant(org.bukkit.enchantments.Enchantment.UNBREAKING, 1, true)
                meta.addItemFlags(org.bukkit.inventory.ItemFlag.HIDE_ENCHANTS)
            }
        }
        return StaticSlot(item) { context ->
            if (activeTab != tab) {
                activeTab = tab
                GuiSounds.click(context.player)
            }
        }
    }

    private fun renderActiveTab(crate: CrateDefinition) {
        for (i in 27..44) slot(i, null)
        when (activeTab) {
            Tab.GENERAL -> renderGeneralTab(crate)
            Tab.KEYS -> renderKeysTab(crate)
            Tab.TIERS -> renderTiersTab(crate)
            Tab.REWARDS -> renderRewardsTab(crate)
            Tab.COSTS -> renderCostsTab(crate)
            Tab.DISPLAY -> renderDisplayTab(crate)
            Tab.ANIMATION -> renderAnimationTab(crate)
            Tab.ELIGIBILITY -> renderEligibilityTab(crate)
            Tab.PREVIEW -> renderPreviewTab(crate)
            Tab.INFO -> renderInfoTab(crate)
        }
    }

    private fun renderGeneralTab(crate: CrateDefinition) {
        slot(27, fieldTile(Material.PAPER, "Name", OwnerText(crate.name)) { ctx -> GeneralMutationSupport.promptName(ctx, crateId) })
        slot(28, fieldTile(stateDye(crate), "Status", crate.lifecycle.state.name) { ctx -> GeneralMutationSupport.cycleState(ctx, crateId) })
        slot(29, fieldTile(Material.TRIPWIRE_HOOK, "Required Keys", crate.requiredKeys.toString()) { ctx -> GeneralMutationSupport.promptRequiredKeys(ctx, crateId) })
        slot(30, fieldTile(Material.CLOCK, "Cooldown", GeneralMutationSupport.formatCooldown(crate.cooldown)) { ctx -> GeneralMutationSupport.promptCooldown(ctx, crateId) })
        slot(31, fieldTile(Material.ENDER_PEARL, "Max Pulls", if (crate.maxPulls < 0) "∞" else crate.maxPulls.toString()) { ctx -> GeneralMutationSupport.promptMaxPulls(ctx, crateId) })
        slot(32, fieldTile(Material.GRASS_BLOCK, "Allowed Worlds", crate.allowedWorlds.joinToString(", ").ifBlank { "all" }) { ctx -> GeneralMutationSupport.promptAllowedWorlds(ctx, crateId) })
        slot(33, fieldTile(Material.STONE_BUTTON, "Left Click", GeneralMutationSupport.leftClickName(crate.interaction.leftClickAction)) { ctx -> GeneralMutationSupport.cycleLeftClick(ctx, crateId) })
    }

    private fun renderKeysTab(crate: CrateDefinition) {
        slot(27, summaryTile(crate.keyDefinition.material, "Material", crate.keyDefinition.material.name))
        slot(28, summaryTile(Material.NAME_TAG, "Name", OwnerText(crate.keyDefinition.name)))
        slot(29, summaryTile(Material.PAPER, "Provider", crate.keyDefinition.provider.name))
        slot(30, summaryTile(Material.ENCHANTED_BOOK, "Glow", crate.keyDefinition.glowing.toString()))
        slot(31, openDedicatedTile("Open Key Editor", Material.WRITABLE_BOOK) { ctx ->
            EditorNavigationSupport.openGui(ctx, KeyEditorGui(crate))
        })
    }

    private fun renderTiersTab(crate: CrateDefinition) {
        val tiers = crate.tiers.values.toList()
        if (tiers.isEmpty()) {
            slot(35, emptyTile("No tiers configured"))
        } else {
            val pageSize = 14
            val totalPages = ((tiers.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            if (tiersPage >= totalPages) tiersPage = totalPages - 1
            val items = tiers.drop(tiersPage * pageSize).take(pageSize)
            val targetSlots = listOf(27, 28, 29, 30, 31, 32, 33, 36, 37, 38, 39, 40, 41, 42)
            for ((i, tier) in items.withIndex()) {
                slot(targetSlots[i], summaryTile(Material.EXPERIENCE_BOTTLE, tier.id, "weight ${tier.weight}"))
            }
        }
        slot(43, openDedicatedTile("Open Tier Editor", Material.WRITABLE_BOOK) { ctx ->
            EditorNavigationSupport.openGui(ctx, TierEditorGui(crate))
        })
    }

    private fun renderRewardsTab(crate: CrateDefinition) {
        val prizes = crate.prizes
        if (prizes.isEmpty()) {
            slot(35, emptyTile("No rewards configured"))
        } else {
            val pageSize = 14
            val totalPages = ((prizes.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            if (rewardsPage >= totalPages) rewardsPage = totalPages - 1
            val items = prizes.drop(rewardsPage * pageSize).take(pageSize)
            val targetSlots = listOf(27, 28, 29, 30, 31, 32, 33, 36, 37, 38, 39, 40, 41, 42)
            for ((i, prize) in items.withIndex()) {
                slot(targetSlots[i], rewardSummaryTile(crate, prize))
            }
        }
        slot(43, openDedicatedTile("New Reward", Material.LIME_DYE) { ctx ->
            EditorNavigationSupport.openGui(ctx, RewardEditorGui(crate))
        })
    }

    private fun renderCostsTab(crate: CrateDefinition) {
        val costs = CostMutationSupport.currencyCosts(crate.costs)
        if (costs.isEmpty()) {
            slot(35, emptyTile("No costs configured"))
        } else {
            val pageSize = 14
            val totalPages = ((costs.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            if (costsPage >= totalPages) costsPage = totalPages - 1
            val items = costs.drop(costsPage * pageSize).take(pageSize)
            val targetSlots = listOf(27, 28, 29, 30, 31, 32, 33, 36, 37, 38, 39, 40, 41, 42)
            for ((i, cost) in items.withIndex()) {
                val index = costsPage * pageSize + i
                slot(targetSlots[i], costTile(cost, index))
            }
        }
        slot(43, fieldTile(Material.LIME_DYE, "Add Cost", "amount of money, such as 12.50") { ctx ->
            CostMutationSupport.promptAddCurrency(ctx, crateId)
        })
    }

    private fun renderDisplayTab(crate: CrateDefinition) {
        slot(27, summaryTile(Material.ITEM_FRAME, "Enabled", crate.display.enabled.toString()))
        slot(28, summaryTile(crate.display.item.material, "Material", crate.display.item.material.name))
        slot(29, summaryTile(Material.PAPER, "Billboard", crate.display.billboard.name))
        slot(30, summaryTile(Material.PAPER, "View Range", crate.display.viewRange.toString()))
        slot(31, summaryTile(Material.PAPER, "Lines", crate.display.lines.size.toString()))
        slot(32, openDedicatedTile("Open Display Editor", Material.WRITABLE_BOOK) { ctx ->
            EditorNavigationSupport.openGui(ctx, DisplayEditorGui(crate))
        })
    }

    private fun renderAnimationTab(crate: CrateDefinition) {
        val animation: CrateAnimationConfig = crate.animation ?: CrateAnimationConfig()
        slot(27, fieldTile(if (animation.enabled) Material.LIME_DYE else Material.GRAY_DYE, "Enabled", animation.enabled.toString()) { ctx ->
            AnimationMutationSupport.toggleEnabled(ctx, crateId)
        })
        slot(28, fieldTile(Material.JUKEBOX, "Template", animation.template) { ctx ->
            AnimationMutationSupport.cycleTemplate(ctx, crateId)
        })
        slot(29, fieldTile(Material.CLOCK, "Duration (ticks)", animation.durationTicks.toString()) { ctx ->
            AnimationMutationSupport.promptDurationTicks(ctx, crateId)
        })
        slot(30, fieldTile(Material.REPEATER, "Tick Interval", animation.tickInterval.toString()) { ctx ->
            AnimationMutationSupport.promptTickInterval(ctx, crateId)
        })
        slot(31, fieldTile(Material.NOTE_BLOCK, "Spin Speed", animation.spinSpeedMultiplier.toString()) { ctx ->
            AnimationMutationSupport.promptSpinSpeed(ctx, crateId)
        })
        slot(32, fieldTile(Material.BEACON, "Decoys", animation.decoyCount.toString()) { ctx ->
            AnimationMutationSupport.promptDecoyCount(ctx, crateId)
        })
        slot(33, fieldTile(Material.HOPPER, "Reveal Tail (ticks)", animation.revealTailTicks.toString()) { ctx ->
            AnimationMutationSupport.promptRevealTail(ctx, crateId)
        })
        slot(34, fieldTile(Material.FEATHER, "Skip Permission", animation.skipPermission) { ctx ->
            AnimationMutationSupport.promptSkipPermission(ctx, crateId)
        })
        val tick = AnimationMutationSupport.SoundField.TICK
        val reveal = AnimationMutationSupport.SoundField.REVEAL
        slot(36, fieldTile(Material.MUSIC_DISC_CAT, "Sound Tick", animation.soundTick ?: "none") { ctx ->
            AnimationMutationSupport.promptSound(ctx, crateId, tick)
        })
        slot(37, fieldTile(Material.MUSIC_DISC_CAT, "Tick Volume", animation.soundTickVolume.toString()) { ctx ->
            AnimationMutationSupport.promptVolume(ctx, crateId, tick)
        })
        slot(38, fieldTile(Material.MUSIC_DISC_CAT, "Tick Pitch", animation.soundTickPitch.toString()) { ctx ->
            AnimationMutationSupport.promptPitch(ctx, crateId, tick)
        })
        slot(39, fieldTile(Material.MUSIC_DISC_CAT, "Tick Pitch Rise", animation.soundTickPitchRise.toString()) { ctx ->
            AnimationMutationSupport.promptPitchRise(ctx, crateId)
        })
        slot(41, fieldTile(Material.MUSIC_DISC_FAR, "Sound Reveal", animation.soundReveal ?: "none") { ctx ->
            AnimationMutationSupport.promptSound(ctx, crateId, reveal)
        })
        slot(42, fieldTile(Material.MUSIC_DISC_FAR, "Reveal Volume", animation.soundRevealVolume.toString()) { ctx ->
            AnimationMutationSupport.promptVolume(ctx, crateId, reveal)
        })
        slot(43, fieldTile(Material.MUSIC_DISC_FAR, "Reveal Pitch", animation.soundRevealPitch.toString()) { ctx ->
            AnimationMutationSupport.promptPitch(ctx, crateId, reveal)
        })
    }

    private fun renderEligibilityTab(crate: CrateDefinition) {
        val perms = crate.requirements.permissions
        val regions = crate.requirements.regions
        slot(27, fieldTile(Material.SHIELD, "Open Perms", perms.open.joinToString().ifBlank { "none" }) { ctx ->
            EligibilityMutationSupport.promptSetPermissions(ctx, crateId, EligibilityMutationSupport.PermissionScope.OPEN)
        })
        slot(28, fieldTile(Material.SHIELD, "Preview Perms", perms.preview.joinToString().ifBlank { "none" }) { ctx ->
            EligibilityMutationSupport.promptSetPermissions(ctx, crateId, EligibilityMutationSupport.PermissionScope.PREVIEW)
        })
        slot(29, fieldTile(Material.SHIELD, "List Perms", perms.list.joinToString().ifBlank { "none" }) { ctx ->
            EligibilityMutationSupport.promptSetPermissions(ctx, crateId, EligibilityMutationSupport.PermissionScope.LIST)
        })
        slot(30, fieldTile(Material.GRASS_BLOCK, "Allowed Regions", regions.allow.joinToString().ifBlank { "none" }) { ctx ->
            EligibilityMutationSupport.promptSetRegions(ctx, crateId, EligibilityMutationSupport.RegionScope.ALLOW)
        })
        slot(31, fieldTile(Material.GRASS_BLOCK, "Denied Regions", regions.deny.joinToString().ifBlank { "none" }) { ctx ->
            EligibilityMutationSupport.promptSetRegions(ctx, crateId, EligibilityMutationSupport.RegionScope.DENY)
        })
        slot(32, fieldTile(if (regions.requireWorldGuard) Material.LIME_DYE else Material.GRAY_DYE, "Require WorldGuard", regions.requireWorldGuard.toString()) { ctx ->
            EligibilityMutationSupport.toggleRequireWorldGuard(ctx, crateId)
        })
    }

    private fun renderPreviewTab(crate: CrateDefinition) {
        val preview = crate.preview ?: CratePreviewConfig()
        slot(27, commandTile(crate, Material.SPYGLASS, "Enabled", preview.enabled.toString(), "preview.enabled"))
        slot(28, commandTile(crate, Material.PAPER, "Rows", preview.rows.toString(), "preview.rows"))
        slot(29, commandTile(crate, Material.PAPER, "Slots", preview.contentSlots.size.toString(), "preview.content-slots"))
        slot(30, commandTile(crate, Material.PAPER, "Show Chances", preview.showChances.toString(), "preview.show-chances"))
        slot(31, commandTile(crate, Material.PAPER, "Show Tiers", preview.showTiers.toString(), "preview.show-tiers"))
    }

    /** The settings only `/slate crate set` changes, each with the path the command takes. */
    private fun renderInfoTab(crate: CrateDefinition) {
        val pity = crate.pityConfig
        val selection = crate.selection
        val windows = crate.lifecycle.seasonalWindows
        slot(27, commandTile(crate, Material.TOTEM_OF_UNDYING, "Pity", (pity?.enabled ?: false).toString(), "pity.enabled"))
        slot(28, commandTile(crate, Material.TOTEM_OF_UNDYING, "Pity Opens", (pity?.opensRequired ?: 0).toString(), "pity.opens-required"))
        slot(29, commandTile(crate, Material.TOTEM_OF_UNDYING, "Pity Tier", pity?.guaranteedTier?.ifBlank { null } ?: "none", "pity.guaranteed-tier"))
        slot(30, commandTile(crate, Material.CLOCK, "Seasonal Windows", windows.joinToString(", ") { "${it.startsAt} to ${it.endsAt}" }.ifBlank { "none" }, "seasonal.windows"))
        slot(31, commandTile(crate, Material.COMPARATOR, "Selection Mode", selection.mode.name.lowercase(), "selection.mode"))
        slot(32, commandTile(crate, Material.COMPARATOR, "Selection Structure", selection.structure.name.lowercase(), "selection.structure"))
        slot(33, commandTile(crate, Material.STRUCTURE_VOID, "Allow Empty", selection.allowEmpty.toString(), "selection.allow-empty"))
        slot(34, commandTile(crate, Material.STRUCTURE_VOID, "Empty Weight", selection.emptyWeight.toString(), "selection.empty-weight"))
        val info = ItemStack(Material.COMMAND_BLOCK)
        info.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_INFO_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_INFO_LORE, mapOf("crate" to crate.id)))
        }
        slot(40, StaticSlot(info))
    }

    private fun renderBottomBar(crate: CrateDefinition) {
        slot(45, fieldTile(Material.HOPPER, "Simulate", "Click to roll N times") { ctx ->
            val rolls = EditorPromptSupport.promptValue(ctx, "How many rolls to simulate?", "Invalid roll count.") {
                it.trim().toIntOrNull()?.coerceIn(1, 100_000)
            } ?: return@fieldTile false
            val dispatcher = SlateAPI.scheduler() ?: return@fieldTile false
            if (!EditorCommands.perform(dispatcher, ctx.player, EditorCommands.simulate(crate.id, rolls))) {
                return@fieldTile false
            }
            GuiSounds.success(ctx.player)
            true
        })
        slot(46, fieldTile(Material.COMPARATOR, "Chances", "Show probability table") { ctx ->
            val dispatcher = SlateAPI.scheduler() ?: return@fieldTile false
            if (!EditorCommands.perform(dispatcher, ctx.player, EditorCommands.chances(crate.id))) {
                return@fieldTile false
            }
            GuiSounds.success(ctx.player)
            true
        })
        slot(48, summaryTile(Material.LIME_WOOL, "Saved", "each change is saved when you make it"))
        slot(50, fieldTile(Material.COMPASS, "Reload from Disk", "load the crate file as it is on disk") { ctx ->
            if (!EditorCrateAccess.reloadFromDisk(ctx.player, crateId)) {
                GuiSounds.denied(ctx.player)
                return@fieldTile false
            }
            GuiSounds.success(ctx.player)
            SlateAPI.messages()?.sendActionBar(ctx.player, MessageKeys.GUI_EDITOR_RELOAD_OK, mapOf("crate" to crate.id))
            true
        })
        slot(53, fieldTile(Material.ARROW, "Back", "Return to Crate Manager") { ctx ->
            EditorNavigationSupport.openGui(ctx, CrateManagerGui())
            true
        })
    }

    private fun fieldTile(material: Material, label: String, value: Any, action: suspend (GuiClickContext) -> Boolean): StaticSlot {
        val item = ItemStack(material)
        val placeholders = mapOf("label" to label, "value" to value)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_FIELD_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_FIELD_LORE, placeholders))
        }
        return StaticSlot(item) { ctx -> action(ctx) }
    }

    private fun summaryTile(material: Material, label: String, value: Any): StaticSlot {
        val item = ItemStack(material)
        val placeholders = mapOf("label" to label, "value" to value)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_FIELD_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_SUMMARY_LORE, placeholders))
        }
        return StaticSlot(item)
    }

    /** A tile that shows [value] and names the `/slate crate set` command that sets [path] of [crate]. */
    private fun commandTile(crate: CrateDefinition, material: Material, label: String, value: Any, path: String): StaticSlot {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_FIELD_NAME, mapOf("label" to label, "value" to value)))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_COMMAND_FIELD_LORE, mapOf("crate" to crate.id, "path" to path)))
        }
        return StaticSlot(item)
    }

    private fun openDedicatedTile(label: String, material: Material, action: suspend (GuiClickContext) -> Unit): StaticSlot {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_OPEN_DEDICATED_NAME, mapOf("label" to label)))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_OPEN_DEDICATED_LORE))
        }
        return StaticSlot(item) { ctx ->
            GuiSounds.navigate(ctx.player)
            action(ctx)
        }
    }

    private fun emptyTile(text: String): StaticSlot {
        val item = ItemStack(Material.BARRIER)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_EMPTY_NAME, mapOf("text" to text)))
        }
        return StaticSlot(item)
    }

    private fun costTile(cost: CrateCost.CurrencyCost, index: Int): StaticSlot {
        val item = ItemStack(Material.GOLD_INGOT)
        val placeholders = mapOf(
            "amount" to so.alaz.slate.economy.MoneyAmounts.format(so.alaz.slate.api.SlateAPI.economy(), cost.amount),
            "index" to index,
        )
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_COST_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_COST_LORE, placeholders))
        }
        return StaticSlot(item) { ctx ->
            when (ctx.clickType) {
                ClickType.SHIFT_RIGHT -> CostMutationSupport.removeCost(ctx, crateId, index)
                else -> CostMutationSupport.promptEditAmount(ctx, crateId, index)
            }
        }
    }

    private fun rewardSummaryTile(crate: CrateDefinition, prize: so.alaz.slate.crate.Prize): StaticSlot {
        val firstItem = prize.items.firstOrNull()
        val stack = firstItem?.let { ItemFactory.visualStackForPrizeItem(it, Material.PAPER) }
            ?: ItemStack(Material.PAPER)
        val placeholders = mapOf("name" to OwnerText(prize.name), "tier" to prize.tier, "weight" to prize.weight)
        stack.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_EDITOR_REWARD_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_EDITOR_REWARD_LORE, placeholders))
        }
        return StaticSlot(stack) { ctx ->
            GuiSounds.navigate(ctx.player)
            EditorNavigationSupport.openGui(ctx, RewardEditorGui(crate, prize.id))
        }
    }

    private fun stateDye(crate: CrateDefinition): Material = when (crate.lifecycle.state) {
        so.alaz.slate.crate.CrateState.ACTIVE -> Material.LIME_DYE
        so.alaz.slate.crate.CrateState.DISABLED -> Material.GRAY_DYE
        so.alaz.slate.crate.CrateState.HIDDEN -> Material.CYAN_DYE
        so.alaz.slate.crate.CrateState.SEASONAL -> Material.YELLOW_DYE
        so.alaz.slate.crate.CrateState.ARCHIVED -> Material.RED_DYE
    }

    private fun blank(): ItemStack {
        val item = ItemStack(Material.GRAY_STAINED_GLASS_PANE)
        item.editMeta { meta -> meta.displayName(net.kyori.adventure.text.Component.empty()) }
        return item
    }

    /**
     * A tab of the editor. A tab with a [nameKey] shows that message as its name and the message under [loreKey]
     * above the common tab lore; any other tab shows the common tab name with its [label].
     */
    enum class Tab(
        val label: String,
        val material: Material,
        val nameKey: String? = null,
        val loreKey: String? = null,
    ) {
        GENERAL("General", Material.BOOK, MessageKeys.GUI_EDITOR_TAB_GENERAL_NAME, MessageKeys.GUI_EDITOR_TAB_GENERAL_LORE),
        KEYS("Keys", Material.TRIPWIRE_HOOK),
        TIERS("Tiers", Material.EXPERIENCE_BOTTLE),
        REWARDS("Rewards", Material.EMERALD, MessageKeys.GUI_EDITOR_TAB_REWARDS_NAME, MessageKeys.GUI_EDITOR_TAB_REWARDS_LORE),
        COSTS("Costs", Material.GOLD_INGOT, MessageKeys.GUI_EDITOR_TAB_COSTS_NAME, MessageKeys.GUI_EDITOR_TAB_COSTS_LORE),
        DISPLAY("Display", Material.ITEM_FRAME),
        ANIMATION("Animation", Material.JUKEBOX, MessageKeys.GUI_EDITOR_TAB_ANIMATION_NAME, MessageKeys.GUI_EDITOR_TAB_ANIMATION_LORE),
        ELIGIBILITY(
            "Eligibility",
            Material.SHIELD,
            MessageKeys.GUI_EDITOR_TAB_ELIGIBILITY_NAME,
            MessageKeys.GUI_EDITOR_TAB_ELIGIBILITY_LORE,
        ),
        PREVIEW("Preview", Material.SPYGLASS, MessageKeys.GUI_EDITOR_TAB_PREVIEW_NAME, MessageKeys.GUI_EDITOR_TAB_PREVIEW_LORE),

        /** The settings only `/slate crate set` changes; the crate header opens it, and it has no tile in the tab bar. */
        INFO("Info", Material.COMMAND_BLOCK),
    }
}
