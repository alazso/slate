package so.alaz.slate.gui.animation

import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import org.bukkit.Sound
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.Prize
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.opening.AnimationEnd
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Scheduler

enum class AnimationState {
    IDLE,
    SPINNING,
    SLOWING,
    REVEALING,
    COMPLETE,
}

/**
 * The opening animation menu of crate [crateId], playing [template] to land on [prize] among [decoys], with the prize
 * items of [display].
 */
class AnimationGui(
    private val crateId: String,
    private val template: AnimationTemplate,
    private val prize: Prize,
    private val decoys: List<Prize>,
    private val display: PrizeDisplay,
    private val tickSound: String? = null,
    private val revealSound: String? = null,
    private val tickVolume: Float = 1.0f,
    private val tickPitch: Float = 1.0f,
    private val tickPitchRise: Float = 0.0f,
    private val revealVolume: Float = 1.0f,
    private val revealPitch: Float = 1.0f,
) : SlateGui(GuiTitle.message(MessageKeys.GUI_ANIMATION_TITLE), 3) {
    private val stateBySession = ConcurrentHashMap<UUID, AnimationState>()
    private val pitchPeakTick = lastTickSoundTick(template)
    private val forceCompleteRequests = ConcurrentHashMap<UUID, Boolean>()
    private val endsBySession = ConcurrentHashMap<UUID, (AnimationEnd) -> Unit>()

    override suspend fun onAfterOpen(player: Player, session: GuiSession) {
        stateBySession[session.sessionId] = AnimationState.IDLE
    }

    override suspend fun onClose(player: Player, session: GuiSession) {
        stateBySession.remove(session.sessionId)
        forceCompleteRequests.remove(session.sessionId)
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        // Timer-driven completion only; clicks do not alter outcome timing.
    }

    /**
     * Plays the animation of [session] to [player], one step a tick on the player's thread, and returns how it ended:
     * [AnimationEnd.PLAYER_LEFT] when the player went offline or retired while it ran, or [playerLeft] was called, and
     * [AnimationEnd.FINISHED] when it ran to its last frame, [abort] ended it, or [scheduler] did not schedule it.
     *
     * A step that throws ends the animation at once with [AnimationEnd.FINISHED]: its task is cancelled, the last
     * frame is shown when it can be rendered, and the error is logged as one warning naming the crate, the template and
     * the prize, and reported under [TICK_ERROR_SOURCE].
     */
    suspend fun play(
        player: Player,
        session: GuiSession,
        scheduler: Scheduler,
    ): AnimationEnd =
        suspendCancellableCoroutine { continuation ->
            var tick = 0
            var revealPlayed = false
            val completed = AtomicBoolean(false)
            val scheduling = AtomicBoolean(true)
            val task = AtomicReference<ScheduledTask?>()

            fun cancelTask() {
                val activeTask = task.get()
                if (activeTask != null && !activeTask.isCancelled) {
                    activeTask.cancel()
                }
            }

            fun finish(end: AnimationEnd) {
                if (!completed.compareAndSet(false, true)) return
                endsBySession.remove(session.sessionId)
                stateBySession[session.sessionId] = AnimationState.COMPLETE
                if (continuation.isActive) {
                    continuation.resume(end)
                }
            }

            fun endAnimation(end: AnimationEnd = AnimationEnd.FINISHED) {
                cancelTask()
                finish(end)
            }

            fun renderFinalFrame() {
                stateBySession[session.sessionId] = AnimationState.COMPLETE
                val frame = template.frame(template.totalTicks, prize, decoys, display)
                frame.slotItems.forEach { (slotIndex, item) ->
                    session.inventory.setItem(slotIndex, item)
                }
            }

            // Ends the animation and rethrows a VirtualMachineError among the failures once it has ended.
            fun fail(error: Throwable) {
                cancelTask()
                var fatal = error as? VirtualMachineError
                try {
                    renderFinalFrame()
                } catch (finalFrameError: Throwable) {
                    error.addSuppressed(finalFrameError)
                    if (fatal == null) fatal = finalFrameError as? VirtualMachineError
                }
                try {
                    LogUtil.warn(
                        TICK_ERROR_SOURCE,
                        "Animation template '${template.id}' of crate '$crateId' failed at tick $tick while showing prize " +
                            "'${prize.id}' to ${player.name}; it was ended at its last frame and the opening continues",
                        error,
                    )
                } finally {
                    finish(AnimationEnd.FINISHED)
                }
                fatal?.let { throw it }
            }

            fun advance() {
                if (!player.isOnline) {
                    endAnimation(AnimationEnd.PLAYER_LEFT)
                    return
                }

                if (forceCompleteRequests.remove(session.sessionId) == true) {
                    renderFinalFrame()
                    revealPlayed = playRevealSound(player, revealPlayed)
                    endAnimation()
                    return
                }

                if (tick < template.totalTicks && template.shouldRenderOnTick(tick)) {
                    stateBySession[session.sessionId] = stateForTick(tick)
                    val frame = template.frame(tick, prize, decoys, display)
                    frame.slotItems.forEach { (slotIndex, item) ->
                        session.inventory.setItem(slotIndex, item)
                    }
                    revealPlayed = playTickSound(player, frame, tick, revealPlayed)
                }

                tick++
                if (tick >= template.totalTicks) {
                    renderFinalFrame()
                    revealPlayed = playRevealSound(player, revealPlayed)
                    endAnimation()
                }
            }

            val step = Runnable {
                if (completed.get()) {
                    return@Runnable
                }
                try {
                    advance()
                } catch (error: Throwable) {
                    fail(error)
                }
            }
            endsBySession[session.sessionId] = { end -> endAnimation(end) }
            // A retired callback that runs before repeatingEntity returns is settled below: the scheduler refused the
            // task when it returns null, and the player retired otherwise.
            val retired = Runnable {
                if (!scheduling.compareAndSet(true, false)) finish(AnimationEnd.PLAYER_LEFT)
            }
            val scheduled = scheduler.repeatingEntity(player, step, retired, ONE_TICK, ONE_TICK)
            task.set(scheduled)
            if (!scheduling.compareAndSet(true, false)) {
                finish(if (scheduled == null) AnimationEnd.FINISHED else AnimationEnd.PLAYER_LEFT)
            }
            if (completed.get()) {
                cancelTask()
            }

            continuation.invokeOnCancellation {
                endsBySession.remove(session.sessionId)
                cancelTask()
            }
        }

    /**
     * Ends the animation [play] runs for [sessionId] at once, without rendering its last frame, so that [play]
     * returns. Does nothing when no animation of that session is running. May be called from any thread.
     */
    fun abort(sessionId: UUID) {
        endsBySession[sessionId]?.invoke(AnimationEnd.FINISHED)
    }

    /**
     * Ends the animation [play] runs for [sessionId] at once, without rendering its last frame, so that [play] returns
     * [AnimationEnd.PLAYER_LEFT]. Does nothing when no animation of that session is running. May be called from any
     * thread.
     */
    fun playerLeft(sessionId: UUID) {
        endsBySession[sessionId]?.invoke(AnimationEnd.PLAYER_LEFT)
    }

    fun requestImmediateCompletion(sessionId: UUID) {
        forceCompleteRequests[sessionId] = true
    }

    fun isComplete(sessionId: UUID): Boolean = stateBySession[sessionId] == AnimationState.COMPLETE

    private fun playTickSound(player: Player, frame: AnimationFrame, tick: Int, revealPlayed: Boolean): Boolean {
        val state = stateForTick(tick)
        val shouldReveal = state == AnimationState.REVEALING
        if (frame.sound != null) {
            playSoundDirect(player, frame.sound, tickVolume, 1.0f)
        }
        if (shouldReveal) {
            if (!revealPlayed) playSoundDirect(player, revealSound, revealVolume, revealPitch)
        } else if (frame.sound == null) {
            val pitch = tickPitchAt(tick, template.totalTicks / 2, pitchPeakTick, tickPitch, tickPitchRise)
            playSoundDirect(player, tickSound, tickVolume, pitch)
        }
        return revealPlayed || (shouldReveal && revealSound != null)
    }

    private fun playRevealSound(player: Player, revealPlayed: Boolean): Boolean {
        if (revealPlayed) return true
        playSoundDirect(player, revealSound, revealVolume, revealPitch)
        return revealSound != null
    }

    private fun playSoundDirect(player: Player, raw: String?, volume: Float, pitch: Float) {
        if (raw.isNullOrBlank()) return
        val sound = runCatching { Sound.valueOf(raw) }.getOrNull() ?: return
        player.playSound(player.location, sound, volume, pitch)
    }

    companion object {
        private val ONE_TICK = Duration.ofMillis(50)

        /** The [so.alaz.taffy.platform.ErrorReports] source of an error thrown by a step of an animation. */
        const val TICK_ERROR_SOURCE = "animation.tick"

        /**
         * The last tick before the reveal tail that the template renders, which is the last tick that can play the
         * tick sound.
         */
        fun lastTickSoundTick(template: AnimationTemplate): Int =
            (template.revealStartTick - 1 downTo 0).firstOrNull(template::shouldRenderOnTick)
                ?: (template.revealStartTick - 1).coerceAtLeast(0)

        /**
         * The tick sound pitch at [tick]: [basePitch] until [slowStart], then rising linearly so [peakTick] plays at
         * `basePitch + rise`, clamped to the client's pitch range.
         */
        fun tickPitchAt(tick: Int, slowStart: Int, peakTick: Int, basePitch: Float, rise: Float): Float {
            if (rise == 0f) return basePitch
            val progress = if (peakTick <= slowStart) {
                if (tick >= peakTick) 1f else 0f
            } else {
                ((tick - slowStart).toFloat() / (peakTick - slowStart)).coerceIn(0f, 1f)
            }
            return (basePitch + rise * progress).coerceIn(CrateAnimationConfig.MIN_PITCH, CrateAnimationConfig.MAX_PITCH)
        }
    }

    private fun stateForTick(tick: Int): AnimationState = when {
        tick < template.totalTicks / 2 -> AnimationState.SPINNING
        tick < template.revealStartTick -> AnimationState.SLOWING
        tick < template.totalTicks -> AnimationState.REVEALING
        else -> AnimationState.COMPLETE
    }
}
