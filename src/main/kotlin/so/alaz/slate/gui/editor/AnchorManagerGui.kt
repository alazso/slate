package so.alaz.slate.gui.editor

import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.GuiText
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.util.LogUtil

/**
 * Admin Anchor Manager.
 *
 *   - Slot 4: refresh tile (warms the anchor cache from storage)
 *   - Slots 10..34: anchor tiles; the lore of a tile whose world is missing on this server says so
 *      - Left-click: teleport to the anchor (must be online + scheduler available)
 *      - Shift-Right-click: remove the anchor and its hologram, also when its world is not loaded. An anchor whose
 *        world is missing on this server is removed by a second Shift-Right-click on it within
 *        [REMOVE_CONFIRM_WINDOW_MILLIS] of the first, which tells the player that every server sharing the database
 *        loses the anchor.
 *   - Slots 48/49/50: prev/page/next
 *   - Slot 53: back
 *
 * [clock] gives the current time in milliseconds.
 */
class AnchorManagerGui(
    private val backFactory: ((Player) -> SlateGui)? = { AdminPanelGui() },
    private val clock: () -> Long = System::currentTimeMillis,
) : SlateGui(
    title = GuiTitle.message(MessageKeys.GUI_ANCHOR_MANAGER_TITLE),
    rows = 6,
) {
    private var page: Int = 0
    private var anchors: List<CrateAnchor> = emptyList()
    private var missingWorlds: Set<String> = emptySet()

    /** The anchor of a missing world whose removal a second Shift-Right-click confirms, or null. */
    @Volatile
    private var armedRemoval: ArmedRemoval? = null

    override suspend fun onBeforeOpen(player: Player) {
        val border = StaticSlot(blank())
        fillBorder(border)

        val service = SlateAPI.anchorService()
        anchors = service?.allAnchors().orEmpty().sortedWith(compareBy({ it.crateId }, { it.worldKey }, { it.x }, { it.y }, { it.z }))
        val totalPages = ((anchors.size + GRID_SLOTS.size - 1) / GRID_SLOTS.size).coerceAtLeast(1)
        if (page >= totalPages) page = totalPages - 1
        if (page < 0) page = 0

        slot(4, refreshTile())
        if (anchors.isEmpty()) {
            slot(22, emptyTile())
        } else {
            val pageItems = anchors.drop(page * GRID_SLOTS.size).take(GRID_SLOTS.size)
            missingWorlds = missingWorlds(pageItems)
            for ((index, anchor) in pageItems.withIndex()) {
                slot(GRID_SLOTS[index], anchorTile(anchor))
            }
        }

        slot(48, prevTile(totalPages))
        slot(49, pageIndicator(totalPages, anchors.size))
        slot(50, nextTile(totalPages))
        slot(53, backTile())
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (session.closeRequested) return
        rebuild(context.player)
    }

    private fun fillBorder(border: StaticSlot) {
        val sz = rows * 9
        for (i in 0 until 9) slot(i, border)
        for (i in (sz - 9) until sz) slot(i, border)
        for (y in 1 until rows - 1) {
            slot(y * 9, border)
            slot((y * 9) + 8, border)
        }
    }

    private fun blank(): ItemStack {
        val item = ItemStack(Material.GRAY_STAINED_GLASS_PANE)
        item.editMeta { meta -> meta.displayName(net.kyori.adventure.text.Component.empty()) }
        return item
    }

    /** The worlds of [pageAnchors] that are missing on this server, or none when they cannot be read. */
    private suspend fun missingWorlds(pageAnchors: List<CrateAnchor>): Set<String> {
        val worlds = SlateAPI.plugin()?.anchorWorlds ?: return emptySet()
        return try {
            worlds.missing(pageAnchors.map { it.worldKey })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("anchor.worlds", "Could not check the worlds of the anchors in the Anchor Manager", failure)
            emptySet()
        }
    }

    private fun anchorTile(anchor: CrateAnchor): StaticSlot {
        val item = ItemStack(Material.LODESTONE)
        val placeholders = mapOf(
            "crate" to anchor.crateId,
            "world" to anchor.worldKey,
            "x" to anchor.x,
            "y" to anchor.y,
            "z" to anchor.z,
        )
        val missing = anchor.worldKey in missingWorlds
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_ANCHOR_MANAGER_TILE_NAME, placeholders))
            val lore = GuiText.lore(MessageKeys.GUI_ANCHOR_MANAGER_TILE_LORE, placeholders)
            meta.lore(if (missing) lore + GuiText.lore(MessageKeys.GUI_ANCHOR_MANAGER_TILE_WORLD_MISSING, placeholders) else lore)
        }
        return StaticSlot(item) { context ->
            handleAnchorClick(context, anchor, missing)
        }
    }

    private fun handleAnchorClick(context: GuiClickContext, anchor: CrateAnchor, worldMissing: Boolean) {
        when (context.clickType) {
            ClickType.SHIFT_RIGHT -> if (!worldMissing || confirmsRemoval(context.player, anchor)) removeAnchor(context, anchor)
            else -> teleport(context, anchor)
        }
    }

    /**
     * Whether this Shift-Right-click on [anchor], whose world is missing on this server, confirms its removal: it is
     * the second on [anchor] within [REMOVE_CONFIRM_WINDOW_MILLIS] of the first. Anchors are stored by world key for
     * every server on the database, so the world may exist on another server that shares it. A click that does not
     * confirm arms [anchor] and tells [player] that its removal removes it for every server on the database.
     */
    private fun confirmsRemoval(player: Player, anchor: CrateAnchor): Boolean {
        val now = clock()
        val armed = armedRemoval
        if (armed != null && armed.anchor == anchor && now < armed.windowEnd) {
            armedRemoval = null
            return true
        }
        armedRemoval = ArmedRemoval(anchor, now + REMOVE_CONFIRM_WINDOW_MILLIS)
        GuiSounds.click(player)
        CommandMessages.dispatchForSender(player) {
            CommandMessages.chat(
                player,
                MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_CONFIRM_SHARED,
                mapOf(
                    "crate" to anchor.crateId,
                    "world" to anchor.worldKey,
                    "x" to anchor.x,
                    "y" to anchor.y,
                    "z" to anchor.z,
                    "seconds" to REMOVE_CONFIRM_WINDOW_MILLIS / 1000,
                ),
            )
        }
        return false
    }

    /**
     * Removes the stored row of [anchor] by its world key and block, so an anchor whose world is not loaded or is
     * missing on this server is removed as one whose world is loaded, then its hologram when its world is loaded.
     */
    private fun removeAnchor(context: GuiClickContext, anchor: CrateAnchor) {
        val service = SlateAPI.anchorService() ?: return
        val scope = SlateAPI.pluginScope() ?: return
        scope.launch {
            val removed = runCatching { service.removeAnchor(anchor.worldKey, anchor.x, anchor.y, anchor.z) }
                .onFailure {
                    if (it !is CancellationException) {
                        LogUtil.error("storage", "Failed to remove an anchor of crate ${anchor.crateId}", it)
                    }
                }
                .getOrDefault(false)
            if (removed) SlateAPI.displayService()?.removeAnchorDisplay(anchor)
            CommandMessages.dispatchForSender(context.player) {
                if (removed) {
                    GuiSounds.success(context.player)
                    SlateAPI.messages()?.sendActionBar(
                        context.player,
                        MessageKeys.GUI_ANCHOR_MANAGER_REMOVE_HOTBAR,
                        mapOf("crate" to anchor.crateId),
                    )
                } else {
                    GuiSounds.denied(context.player)
                }
            }
            rebuildAndRefresh(context.player, context.session.inventory)
        }
    }

    /** Teleports the player above [anchor], or denies the click when the world of [anchor] is not loaded. */
    private fun teleport(context: GuiClickContext, anchor: CrateAnchor) {
        val world = NamespacedKey.fromString(anchor.worldKey)?.let(Bukkit::getWorld)
        if (world == null) {
            GuiSounds.denied(context.player)
            return
        }
        val scheduler = SlateAPI.scheduler() ?: return
        val location = Location(
            world,
            anchor.x.toDouble() + 0.5,
            anchor.y.toDouble() + 1.0,
            anchor.z.toDouble() + 0.5,
        )
        GuiSounds.navigate(context.player)
        scheduler.entity(context.player) {
            context.player.teleportAsync(location)
            SlateAPI.messages()?.sendActionBar(
                context.player,
                MessageKeys.GUI_ANCHOR_MANAGER_TP_HOTBAR,
                mapOf("crate" to anchor.crateId),
            )
        }
        context.session.closeRequested = true
    }

    private fun refreshTile(): StaticSlot {
        val item = ItemStack(Material.ENDER_EYE)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_ANCHOR_MANAGER_REFRESH_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_ANCHOR_MANAGER_REFRESH_LORE))
        }
        return StaticSlot(item) { context ->
            val service = SlateAPI.anchorService() ?: return@StaticSlot
            val scope = SlateAPI.pluginScope() ?: return@StaticSlot
            scope.launch {
                runCatching { service.warmCache() }.onFailure {
                    if (it !is CancellationException) {
                        LogUtil.error("storage", "Failed to reload crate anchors", it)
                    }
                }
                rebuildAndRefresh(context.player, context.session.inventory)
                CommandMessages.dispatchForSender(context.player) {
                    GuiSounds.success(context.player)
                    CommandMessages.chat(
                        context.player,
                        MessageKeys.GUI_ANCHOR_MANAGER_REFRESH_RESULT,
                        mapOf("count" to anchors.size),
                    )
                }
            }
        }
    }

    private fun emptyTile(): StaticSlot {
        val item = ItemStack(Material.BARRIER)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_ANCHOR_MANAGER_EMPTY_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_ANCHOR_MANAGER_EMPTY_LORE))
        }
        return StaticSlot(item)
    }

    private fun prevTile(totalPages: Int): StaticSlot {
        val item = ItemStack(if (page > 0) Material.ARROW else Material.GRAY_DYE)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_PREV_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_PREV_LORE))
        }
        return StaticSlot(item) { context ->
            if (page > 0) {
                page -= 1
                GuiSounds.pageTurn(context.player)
            } else {
                GuiSounds.denied(context.player)
            }
        }
    }

    private fun nextTile(totalPages: Int): StaticSlot {
        val item = ItemStack(if (page + 1 < totalPages) Material.ARROW else Material.GRAY_DYE)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_NEXT_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_NEXT_LORE))
        }
        return StaticSlot(item) { context ->
            if (page + 1 < totalPages) {
                page += 1
                GuiSounds.pageTurn(context.player)
            } else {
                GuiSounds.denied(context.player)
            }
        }
    }

    private fun pageIndicator(totalPages: Int, count: Int): StaticSlot {
        val item = ItemStack(Material.PAPER)
        val placeholders = mapOf("page" to (page + 1), "total" to totalPages, "count" to count)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_PAGE_INDICATOR_NAME, placeholders))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_PAGE_INDICATOR_LORE, placeholders))
        }
        return StaticSlot(item)
    }

    private fun backTile(): StaticSlot {
        val factory = backFactory
        val item = ItemStack(Material.ARROW)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_BACK_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_BACK_LORE))
        }
        return StaticSlot(item) { context ->
            GuiSounds.navigate(context.player)
            if (factory != null) SlateAPI.guiService()?.openGui(context.player, factory(context.player))
            else context.session.closeRequested = true
        }
    }

    private data class ArmedRemoval(
        val anchor: CrateAnchor,
        val windowEnd: Long,
    )

    companion object {
        /** How long after a first Shift-Right-click on an anchor of a missing world a second one removes it. */
        const val REMOVE_CONFIRM_WINDOW_MILLIS = 10_000L

        private val GRID_SLOTS = listOf(
            10, 11, 12, 13, 14, 15, 16,
            19, 20, 21, 22, 23, 24, 25,
            28, 29, 30, 31, 32, 33, 34,
            37, 38, 39, 40, 41, 42, 43,
        )
    }
}
