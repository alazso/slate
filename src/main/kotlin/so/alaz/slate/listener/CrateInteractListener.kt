package so.alaz.slate.listener

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Event.Result.DENY
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageAbortEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.inventory.EquipmentSlot
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.event.CrateInteractEvent
import so.alaz.slate.gui.preview.PreviewGui
import so.alaz.slate.key.KeyService
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpenService
import so.alaz.slate.opening.OpeningResult
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.command.sub.PreviewCommand
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import kotlin.coroutines.cancellation.CancellationException

class CrateInteractListener(
    private val pluginScope: CoroutineScope,
    private val keyService: KeyService,
    private val openService: OpenService,
    private val anchorService: AnchorService,
    private val dispatcher: Dispatcher,
    private val openClicks: OpenClickThrottle = OpenClickThrottle(),
    private val breakConfirmations: AnchorBreakConfirmations = AnchorBreakConfirmations(),
    private val configProvider: () -> PluginConfig = { PluginConfig() },
) : Listener {
    /**
     * Refuses the break of an anchored block unless its player can manage anchors and sneaks, and, with the break
     * confirmation on, the break is confirmed. The anchor of a break that goes through is removed by [onBlockBroken].
     */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) {
        val location = event.block.location
        val anchoredCrateId = anchorService.crateIdAtCached(location) ?: return
        if (canManageAnchors(event.player).not()) {
            event.isCancelled = true
            CommandMessages.chat(event.player, MessageKeys.ANCHOR_BREAK_DENIED, mapOf("crate" to anchoredCrateId))
            return
        }
        if (event.player.isSneaking.not()) {
            event.isCancelled = true
            CommandMessages.chat(event.player, MessageKeys.ANCHOR_BREAK_SNEAK_REQUIRED, mapOf("crate" to anchoredCrateId))
            return
        }

        val breakConfig = configProvider().anchors
        if (breakConfig.breakConfirmEnabled.not()) return
        val windowMillis = breakConfig.breakConfirmWindowSeconds.coerceAtLeast(1L) * 1000L
        if (breakConfirmations.confirm(event.player.uniqueId, location, windowMillis)) return
        event.isCancelled = true
        CommandMessages.chat(
            event.player,
            MessageKeys.ANCHOR_BREAK_CONFIRM_REQUIRED,
            mapOf("crate" to anchoredCrateId, "seconds" to breakConfig.breakConfirmWindowSeconds),
        )
    }

    /**
     * Removes the anchor and the hologram of an anchored block whose break no plugin cancelled, so a break another
     * plugin cancels after [onBlockBreak] keeps both.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockBroken(event: BlockBreakEvent) {
        val location = event.block.location
        val anchoredCrateId = anchorService.crateIdAtCached(location) ?: return
        launchForPlayer {
            removeAnchorAfterBreak(event.player, location, anchoredCrateId)
        }
    }

    /** Drops the confirmation of a dig its player stopped before the block broke. */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onDigAbort(event: BlockDamageAbortEvent) {
        breakConfirmations.digStopped(event.player.uniqueId, event.block.location)
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        if (
            event.action != Action.RIGHT_CLICK_BLOCK &&
            event.action != Action.RIGHT_CLICK_AIR &&
            event.action != Action.LEFT_CLICK_BLOCK
        ) {
            return
        }

        val clickedLocation = event.clickedBlock?.location
        val anchoredCrateId = clickedLocation?.let { anchorService.crateIdAtCached(it) }
        if (
            clickedLocation != null &&
            anchoredCrateId != null &&
            event.action == Action.LEFT_CLICK_BLOCK &&
            startsBreaking(event.player)
        ) {
            // Not cancelled, so the server starts the dig whose end fires the BlockBreakEvent onBlockBreak handles.
            breakConfirmations.digStarted(event.player.uniqueId, clickedLocation)
            return
        }
        if (anchoredCrateId != null) {
            event.isCancelled = true
            event.setUseInteractedBlock(DENY)
            event.setUseItemInHand(DENY)
        }

        // A copy, since the opening reads it off the player's thread.
        val item = event.item?.clone()
        val rightClick = event.action == Action.RIGHT_CLICK_BLOCK || event.action == Action.RIGHT_CLICK_AIR
        val heldKeyCrate = if (anchoredCrateId == null && rightClick) item?.let(keyService::getCrateForKey) else null
        if (heldKeyCrate != null) {
            // Cancelled before vanilla handles the click, so a placeable key item is not placed and the clicked
            // block is not used on top of the key the opening consumes.
            event.isCancelled = true
            event.setUseInteractedBlock(DENY)
            event.setUseItemInHand(DENY)
        }
        val openedCrateId = if (rightClick) anchoredCrateId ?: heldKeyCrate?.id else null
        val openId = if (openedCrateId != null) {
            when (val decision = openClicks.click(event.player.uniqueId, openedCrateId)) {
                is OpenClickThrottle.Decision.Accept -> decision.openId
                OpenClickThrottle.Decision.RefuseAndNotify -> {
                    sendOpenFailure(event.player, ALREADY_OPENING)
                    return
                }
                OpenClickThrottle.Decision.Refuse -> return
            }
        } else {
            null
        }
        launchForPlayer {
            try {
                handleInteract(event, anchoredCrateId, heldKeyCrate, item, openId)
            } finally {
                // Ends an open that stopped before openFromClick ended it; a no-op otherwise.
                if (openedCrateId != null && openId != null) {
                    openClicks.finishOpen(event.player.uniqueId, openedCrateId, openId, opened = false)
                }
            }
        }
    }

    /**
     * Handles the click of [event] off the event thread. [openId] is the [OpenClickThrottle.Decision.Accept] of a
     * right-click that opens a crate, and null for any other click.
     */
    private suspend fun handleInteract(
        event: PlayerInteractEvent,
        anchoredCrateId: String?,
        heldKeyCrate: CrateDefinition?,
        item: org.bukkit.inventory.ItemStack?,
        openId: Long?,
    ) {
        val player = event.player
        if (anchoredCrateId != null) {
            val anchoredCrate = SlateAPI.crateManager()?.byId(anchoredCrateId)
            if (anchoredCrate == null) {
                dispatcher.runForPlayer(player) {
                    CommandMessages.chat(player, MessageKeys.ANCHOR_UNKNOWN_TARGET, mapOf("crate" to anchoredCrateId))
                }
                return
            }
            when (event.action) {
                Action.RIGHT_CLICK_BLOCK,
                Action.RIGHT_CLICK_AIR,
                -> if (openId != null) openFromClick(player, anchoredCrate, item, openId)

                Action.LEFT_CLICK_BLOCK -> {
                    if (anchoredCrate.interaction.leftClickAction == CrateLeftClickAction.OPEN_PREVIEW) {
                        openPreviewForLeftClick(player, anchoredCrate)
                    }
                }

                else -> Unit
            }
            return
        }

        val crate = heldKeyCrate ?: return
        if (openId == null) return
        val interactEvent = CrateInteractEvent(player, crate)
        dispatcher.runForPlayer(player) {
            player.server.pluginManager.callEvent(interactEvent)
        }
        if (interactEvent.isCancelled) return
        openFromClick(player, crate, item, openId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        openClicks.forget(event.player.uniqueId)
        breakConfirmations.forget(event.player.uniqueId)
    }

    /** Launches [block] in the plugin scope. It ends without an error when the player's thread takes no task. */
    private fun launchForPlayer(block: suspend () -> Unit) {
        pluginScope.launch {
            try {
                block()
            } catch (_: EntityUnavailableException) {
                LogUtil.debug("A crate interaction ended early: the player's thread took no task")
            }
        }
    }

    /**
     * Opens [crate] for [player] from the accepted click [openId] and ends the open in [openClicks]. A failure is told
     * to [player] and is the run's message. When the crate opened and a refused click of the run is owed a message,
     * [player] gets the already-opening message.
     */
    private suspend fun openFromClick(
        player: Player,
        crate: CrateDefinition,
        item: org.bukkit.inventory.ItemStack?,
        openId: Long,
    ) {
        val result = openService.openFromInteraction(player, crate, item)
        val opened = result !is OpeningResult.Failure
        val owed = openClicks.finishOpen(player.uniqueId, crate.id, openId, opened)
        when {
            result is OpeningResult.Failure -> dispatcher.runForPlayer(player) { sendOpenFailure(player, result) }
            owed -> dispatcher.runForPlayer(player) { sendOpenFailure(player, ALREADY_OPENING) }
        }
    }

    /** Tells [player] why an opening failed. Call on the player's thread. */
    private fun sendOpenFailure(player: Player, failure: OpeningResult.Failure) {
        CommandMessages.chat(
            player,
            MessageKeys.OPEN_FAILED_REASON,
            mapOf("reason" to CommandMessages.openFailureReason(failure)),
        )
    }

    /**
     * Opens the preview of [crate] for [player] when [CommandMessages.checkPreview] allows it, and otherwise tells
     * [player] why not. The permissions and the eligibility are read in one task on the player's thread, which also
     * sends the refusal. When the crate's preview menu is off or does not open, [player] gets the chat preview
     * `/crates preview` sends.
     */
    private suspend fun openPreviewForLeftClick(player: Player, crate: CrateDefinition) {
        val eligibilityService = SlateAPI.crateEligibilityService()
        val allowed = dispatcher.runForPlayer(player) {
            CommandMessages.checkPreview(player, crate, eligibilityService)
        }
        if (!allowed) return
        val guiService = SlateAPI.guiService()
        if (guiService != null && crate.preview?.enabled == true) {
            val opened = runCatching {
                guiService.openGui(player, PreviewGui(crate))
            }.onFailure {
                if (it !is CancellationException) {
                    LogUtil.error("gui.open", "Failed to open the preview of crate ${crate.id}", it)
                }
            }.isSuccess
            if (opened) return
        }
        dispatcher.runForPlayer(player) {
            PreviewCommand.sendChatPreview(player, crate)
        }
    }

    private fun canManageAnchors(player: Player): Boolean =
        player.hasPermission(SlatePermissions.ADMIN_ANCHOR_SET) ||
            player.hasPermission(SlatePermissions.ADMIN_ANCHOR_REMOVE)

    /**
     * Whether a left click of [player] on an anchored block starts breaking it: [player] sneaks and can manage
     * anchors. Call on the player's thread.
     */
    private fun startsBreaking(player: Player): Boolean = player.isSneaking && canManageAnchors(player)

    private suspend fun removeAnchorAfterBreak(player: Player, location: Location, crateId: String) {
        val removed = anchorService.removeAnchor(location)
        if (!removed) return
        SlateAPI.displayService()?.removeDisplayGroupAt(
            ownerType = "crate",
            ownerId = crateId,
            location = location.clone().add(0.5, 0.5, 0.5),
        )
        SlateAPI.displayService()?.reloadDisplays()
        dispatcher.runForPlayer(player) {
            CommandMessages.chat(player, MessageKeys.ANCHOR_BREAK_REMOVED, mapOf("crate" to crateId))
        }
    }

    private companion object {
        val ALREADY_OPENING = OpeningResult.Failure(FailureReason.ALREADY_OPENING)
    }
}
