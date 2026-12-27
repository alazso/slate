package so.alaz.slate.gui

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.time.Duration
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.plugin.Plugin
import so.alaz.slate.config.AnimationCloseSafeguard
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.Prize
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.gui.animation.AgencyPickAnimation
import so.alaz.slate.gui.animation.AnimationGui
import so.alaz.slate.gui.animation.AnimationTemplate
import so.alaz.slate.gui.animation.CsgoAnimation
import so.alaz.slate.gui.animation.PrizeDisplay
import so.alaz.slate.gui.animation.SlotMachineAnimation
import so.alaz.slate.opening.AnimationEnd
import so.alaz.slate.opening.OpeningAnimator
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.Scheduler

/**
 * Opens, refreshes and closes Slate's menus and runs their click handlers in the plugin scope. Inventory work runs on
 * the region thread owning the player: through [dispatcher] where a coroutine waits for it, and through the entity
 * tasks of [scheduler] where nothing waits. A menu whose player's thread takes no task is left as it is, without an
 * error.
 *
 * A click whose handler asked the player through Taffy's prompts, which set [GuiSession.reopenRequested], opens its
 * menu again once the handler returns, the same [SlateGui] with what it holds, unless another menu of Slate opened for
 * the player meanwhile, even one closed since, the player is dead or [ownScreen] tells, on the player's thread, that
 * another inventory is open, or [closeAll] ran.
 */
class GuiService(
    private val plugin: Plugin,
    private val scheduler: Scheduler,
    private val dispatcher: Dispatcher,
    private val pluginScope: CoroutineScope,
    private val prizeDisplay: (Prize, List<Prize>) -> PrizeDisplay = PrizeDisplay::build,
    private val ownScreen: (Player) -> Boolean = ::onOwnScreen,
    private val pluginConfigProvider: () -> PluginConfig,
) : Listener, OpeningAnimator {
    private val sessionsByPlayer = ConcurrentHashMap<UUID, GuiSession>()
    private val sessionsByHolderId = ConcurrentHashMap<UUID, GuiSession>()
    private val openMutexByPlayer = ConcurrentHashMap<UUID, Mutex>()
    private val clickInFlightByPlayer = ConcurrentHashMap<UUID, AtomicBoolean>()
    private val shuttingDown = AtomicBoolean(false)
    private val playingAnimations = ConcurrentHashMap<UUID, PlayingAnimation>()

    /** The session of the menu of Slate opened last for each online player, kept after that menu closes. */
    private val lastOpenedByPlayer = ConcurrentHashMap<UUID, GuiSession>()

    /** Counts the calls of [refreshOpen], each counted before it looks for the menus it redraws. */
    private val refreshes = AtomicLong()

    /** Set for good by [closeAll], after which no menu opens again for a click whose ask ends. */
    @Volatile
    private var closed = false

    /**
     * Opens [gui] for [player] in place of the menu [player] has open. Opens nothing when the player's thread takes no
     * task, because the player quit or Slate is disabling.
     */
    suspend fun openGui(player: Player, gui: SlateGui) {
        openMutexByPlayer.computeIfAbsent(player.uniqueId) { Mutex() }.withLock {
            sessionsByPlayer[player.uniqueId]?.let { closeSession(player, it) }
            openLocked(player, gui) { true }
        }
    }

    /**
     * Opens the menu of [session] again for [player] after an ask of its click closed it. Gives false, opening
     * nothing, when [session] is still the player's open menu, so the caller redraws it. Gives true otherwise, having
     * opened it unless [closeAll] ran, the player is offline, another menu of Slate opened for the player after
     * [session] did, or, on the player's thread, the player is dead or [ownScreen] tells that the player sees another
     * inventory.
     */
    private suspend fun reopen(player: Player, session: GuiSession): Boolean {
        val playerId = player.uniqueId
        if (closed || !player.isOnline) return true
        val mutex = openMutexByPlayer.computeIfAbsent(playerId) { Mutex() }
        mutex.withLock {
            val current = sessionsByPlayer[playerId]
            if (current === session) return false
            if (current == null && lastOpenedByPlayer[playerId] === session && !closed) {
                openLocked(player, session.gui) { !it.isDead && ownScreen(it) }
            }
        }
        if (!player.isOnline) openMutexByPlayer.remove(playerId, mutex)
        return true
    }

    /**
     * Opens [gui] for [player] when [opens] takes the player on the player's thread, and records its session. Opens
     * nothing when the player's thread takes no task. Draws the menu again once it is recorded when [refreshOpen] ran
     * while it opened, which found no session of it to redraw. Runs under the player's open lock.
     */
    private suspend fun openLocked(player: Player, gui: SlateGui, opens: (Player) -> Boolean) {
        val refreshesBefore = refreshes.get()
        val session = try {
            gui.open(player, dispatcher, opens)
        } catch (_: EntityUnavailableException) {
            null
        } ?: return
        val holder = session.inventory.holder as? GuiInventoryHolder
        sessionsByPlayer[player.uniqueId] = session
        lastOpenedByPlayer[player.uniqueId] = session
        if (holder != null) {
            sessionsByHolderId[holder.holderId] = session
        }
        if (gui !is AnimationGui && refreshes.get() != refreshesBefore) {
            try {
                gui.rebuildAndRefresh(player, dispatcher, session.inventory)
            } catch (_: EntityUnavailableException) {
                return
            }
        }
    }

    /**
     * Builds the display items of [prize] and [decoys] through [prizeDisplay], opens the animation menu for [player]
     * and plays it. A quit or a kick of the player while it plays stops it at once and gives
     * [AnimationEnd.PLAYER_LEFT]. Returns [AnimationEnd.FINISHED] without playing when a display item cannot be built,
     * which is logged as one warning and reported under [ITEMS_ERROR_SOURCE], when the menu does not open, and when the
     * animation runs past the configured timeout or fails.
     */
    override suspend fun playAnimation(
        player: Player,
        crateId: String,
        animationConfig: CrateAnimationConfig,
        prize: Prize,
        decoys: List<Prize>,
    ): AnimationEnd {
        val template = templateFor(animationConfig)
        val display = try {
            prizeDisplay(prize, decoys)
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is CancellationException) throw error
            LogUtil.warn(
                ITEMS_ERROR_SOURCE,
                "The animation items of crate '$crateId' could not be built for prize '${prize.id}' and template " +
                    "'${template.id}'; the opening of ${player.name} continues without its animation",
                error,
            )
            return AnimationEnd.FINISHED
        }
        val gui = AnimationGui(
            crateId = crateId,
            template = template,
            prize = prize,
            decoys = decoys,
            display = display,
            tickSound = animationConfig.soundTick,
            revealSound = animationConfig.soundReveal,
            tickVolume = animationConfig.soundTickVolume,
            tickPitch = animationConfig.soundTickPitch,
            tickPitchRise = animationConfig.soundTickPitchRise,
            revealVolume = animationConfig.soundRevealVolume,
            revealPitch = animationConfig.soundRevealPitch,
        )
        openGui(player, gui)
        val session = sessionsByPlayer[player.uniqueId]?.takeIf { it.gui === gui } ?: return AnimationEnd.FINISHED
        val timeoutSeconds = pluginConfigProvider().gui.animationTimeoutSeconds.coerceAtLeast(1)
        playingAnimations[session.sessionId] = PlayingAnimation(player.uniqueId, gui)
        val end = try {
            runCatching {
                withTimeout(timeoutSeconds.seconds) {
                    gui.play(player, session, scheduler)
                }
            }.onFailure {
                if (it !is CancellationException) {
                    LogUtil.error("gui.animation", "Opening animation failed for ${player.name}", it)
                }
            }.getOrDefault(AnimationEnd.FINISHED)
        } finally {
            playingAnimations.remove(session.sessionId)
        }
        if (end == AnimationEnd.PLAYER_LEFT) return end
        scheduler.delayedEntity(player, { closeFinishedAnimation(player, session) }, {}, Duration.ofSeconds(5))
        return end
    }

    /**
     * Rebuilds and redraws every open menu that [shows] accepts, other than an opening animation, each in a coroutine
     * of the plugin scope.
     */
    fun refreshOpen(shows: (SlateGui) -> Boolean) {
        refreshes.incrementAndGet()
        sessionsByPlayer.values.toList().forEach { session ->
            val gui = session.gui
            if (gui is AnimationGui || !shows(gui)) return@forEach
            val player = plugin.server.getPlayer(session.playerId) ?: return@forEach
            pluginScope.launch {
                runCatching {
                    gui.rebuildAndRefresh(player, dispatcher, session.inventory)
                }.onFailure {
                    if (it !is CancellationException && it !is EntityUnavailableException) {
                        LogUtil.error("gui.refresh", "GUI refresh failed for ${player.name}", it)
                    }
                }
            }
        }
    }

    fun register() {
        plugin.server.pluginManager.registerEvents(this, plugin)
    }

    /**
     * Ends every running animation, so the openings waiting on one resume, then closes every open menu, and opens no
     * menu again afterwards for a click whose ask ends. Slate calls this while it disables, before [Scheduler.close],
     * which stops an animation without ending it.
     */
    fun closeAll() {
        closed = true
        shuttingDown.set(true)
        playingAnimations.forEach { (sessionId, playing) -> playing.gui.abort(sessionId) }
        sessionsByPlayer.values.toList().forEach { session ->
            val player = plugin.server.getPlayer(session.playerId) ?: return@forEach
            val close = Runnable { player.closeInventory() }
            scheduler.entity(player, close, close)
        }
        sessionsByPlayer.clear()
        sessionsByHolderId.clear()
        lastOpenedByPlayer.clear()
        openMutexByPlayer.clear()
        clickInFlightByPlayer.clear()
        shuttingDown.set(false)
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventoryClick(event: InventoryClickEvent) {
        val holder = event.view.topInventory.holder as? GuiInventoryHolder ?: return
        val session = sessionsByHolderId[holder.holderId] ?: return
        val player = event.whoClicked as? Player ?: return
        if (!session.isOwner(player)) return
        if (!session.passesDebounce(pluginConfigProvider().gui.clickCooldownMs)) {
            event.isCancelled = true
            return
        }
        if (event.rawSlot !in 0 until event.view.topInventory.size) {
            event.isCancelled = true
            return
        }
        val clickGuard = clickInFlightByPlayer.computeIfAbsent(player.uniqueId) { AtomicBoolean(false) }
        if (!clickGuard.compareAndSet(false, true)) {
            event.isCancelled = true
            return
        }
        event.isCancelled = true
        val slot = session.gui.getSlot(event.rawSlot)
        pluginScope.launch {
            runCatching {
                val context = GuiClickContext(
                    player = player,
                    session = session,
                    slotIndex = event.rawSlot,
                    clickType = event.click,
                )
                session.gui.onClick(context, session, slot)
                if (session.closeRequested) {
                    session.closeRequested = false
                    scheduler.entity(player) {
                        player.closeInventory()
                    }
                    return@runCatching
                }
                if (session.gui is AnimationGui) {
                    return@runCatching
                }
                if (session.reopenRequested) {
                    session.reopenRequested = false
                    if (reopen(player, session)) return@runCatching
                }
                session.gui.refresh(player, dispatcher, session.inventory)
            }.onFailure {
                if (it !is CancellationException && it !is EntityUnavailableException) {
                    LogUtil.error("gui.click", "GUI click handling failed for ${player.name}", it)
                }
            }.also {
                clickGuard.set(false)
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onInventoryDrag(event: InventoryDragEvent) {
        val holder = event.view.topInventory.holder as? GuiInventoryHolder ?: return
        if (sessionsByHolderId.containsKey(holder.holderId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun onInventoryClose(event: InventoryCloseEvent) {
        val holder = event.inventory.holder as? GuiInventoryHolder ?: return
        val session = sessionsByHolderId[holder.holderId] ?: return
        val player = event.player as? Player ?: return
        val animationGui = session.gui as? AnimationGui
        val isAnimationActive = animationGui != null && !animationGui.isComplete(session.sessionId)
        if (isAnimationActive && event.reason == InventoryCloseEvent.Reason.DISCONNECT) {
            animationGui.playerLeft(session.sessionId)
        } else if (!shuttingDown.get() && isAnimationActive) {
            when (pluginConfigProvider().gui.animationCloseSafeguard) {
                AnimationCloseSafeguard.COMPLETE_ON_CLOSE -> {
                    animationGui.requestImmediateCompletion(session.sessionId)
                }

                AnimationCloseSafeguard.PREVENT_CLOSE_UNTIL_COMPLETE -> {
                    scheduler.entity(player) {
                        player.openInventory(session.inventory)
                    }
                    return
                }
            }
        }
        sessionsByHolderId.remove(holder.holderId)
        sessionsByPlayer.remove(session.playerId)
        clickInFlightByPlayer.remove(session.playerId)
        pluginScope.launch {
            runCatching {
                session.gui.onClose(player, session)
            }.onFailure {
                if (it !is CancellationException) {
                    LogUtil.error("gui.close", "GUI close handling failed for ${player.name}", it)
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onItemPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        if (sessionsByPlayer.containsKey(player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        if (sessionsByPlayer.containsKey(event.player.uniqueId)) {
            event.isCancelled = true
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun onSwapHand(event: PlayerSwapHandItemsEvent) {
        if (sessionsByPlayer.containsKey(event.player.uniqueId)) {
            event.isCancelled = true
        }
    }

    /**
     * Stops the animations of a player who quits or is kicked, so the openings waiting on them resume with
     * [AnimationEnd.PLAYER_LEFT], and forgets the player's menus.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = false)
    fun onQuit(event: PlayerQuitEvent) {
        val playerId = event.player.uniqueId
        playingAnimations.forEach { (sessionId, playing) ->
            if (playing.playerId == playerId) playing.gui.playerLeft(sessionId)
        }
        clickInFlightByPlayer.remove(playerId)
        openMutexByPlayer.remove(playerId)
        lastOpenedByPlayer.remove(playerId)
        val session = sessionsByPlayer.remove(playerId) ?: return
        val holder = session.inventory.holder as? GuiInventoryHolder
        if (holder != null) {
            sessionsByHolderId.remove(holder.holderId)
        }
    }

    private fun closeSession(player: Player, session: GuiSession) {
        scheduler.entity(player) { player.closeInventory() }
        sessionsByPlayer.remove(session.playerId)
        clickInFlightByPlayer.remove(session.playerId)
        val holder = session.inventory.holder as? GuiInventoryHolder
        if (holder != null) {
            sessionsByHolderId.remove(holder.holderId)
        }
    }

    /** Closes the finished animation [session] of [player] when it is still the open menu. Runs on the player's thread. */
    private fun closeFinishedAnimation(player: Player, session: GuiSession) {
        val activeSession = sessionsByPlayer[player.uniqueId]
        if (activeSession?.sessionId != session.sessionId) return
        val activeAnimation = activeSession.gui as? AnimationGui ?: return
        if (!activeAnimation.isComplete(activeSession.sessionId)) return
        if (player.openInventory.topInventory.holder is GuiInventoryHolder) {
            player.closeInventory()
        }
    }

    /** The animation [gui] that a coroutine plays for the player [playerId]. */
    private data class PlayingAnimation(val playerId: UUID, val gui: AnimationGui)

    companion object {
        /** The [so.alaz.taffy.platform.ErrorReports] source of an animation item that cannot be built. */
        const val ITEMS_ERROR_SOURCE = "animation.items"

        /**
         * Whether [player] sees their own crafting or creative screen and no other inventory. Runs on the player's
         * thread, on a running server, where [InventoryType] loads.
         */
        internal fun onOwnScreen(player: Player): Boolean {
            val type = player.openInventory.type
            return type == InventoryType.CRAFTING || type == InventoryType.CREATIVE
        }
    }

    internal fun templateFor(config: CrateAnimationConfig): AnimationTemplate = when (config.template.lowercase()) {
        "slot-machine" -> SlotMachineAnimation(
            totalTicks = config.durationTicks,
            tickInterval = config.tickInterval,
            spinSpeedMultiplier = config.spinSpeedMultiplier,
            revealTailTicks = config.revealTailTicks,
        )

        "agency-pick" -> AgencyPickAnimation(
            totalTicks = config.durationTicks,
            tickInterval = config.tickInterval,
            spinSpeedMultiplier = config.spinSpeedMultiplier,
            revealTailTicks = config.revealTailTicks,
        )

        else -> CsgoAnimation(
            totalTicks = config.durationTicks,
            tickInterval = config.tickInterval,
            spinSpeedMultiplier = config.spinSpeedMultiplier,
            revealTailTicks = config.revealTailTicks,
        )
    }
}

