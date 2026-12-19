package so.alaz.slate.listener

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Lets through one world click that opens a crate per run of clicks of a player on that crate. A click is accepted
 * when the player made no such click on the same crate in the [windowMillis] before it. Every click, accepted or
 * refused, starts a new window, so a held right-click, which the client repeats every 4 ticks, is one run and opens
 * once.
 *
 * A run gets at most one message. While the open of the accepted click runs, a refused click sends nothing and is
 * owed the already-opening message instead: [finishOpen] hands that message to the caller when the crate opened, and
 * drops it when the open failed, since the caller then reports the failure. After the open has finished, the first
 * refused click of a run that has had no message is told at once. Safe to call from any thread.
 */
class OpenClickThrottle(
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    sealed interface Decision {
        /** Accepted: open the crate, then call [finishOpen] with [openId]. */
        data class Accept(val openId: Long) : Decision

        /** Refused, and the run has had no message yet: tell the player now. */
        data object RefuseAndNotify : Decision

        /** Refused without a message: the run has had its message, or gets it from [finishOpen]. */
        data object Refuse : Decision
    }

    /** Records a click of [playerId] on [crateId] and decides whether it may open the crate. */
    fun click(playerId: UUID, crateId: String): Decision {
        val now = clock()
        var decision: Decision = Decision.Refuse
        runs.compute(RunKey(playerId, crateId)) { _, run ->
            when {
                run == null || now - run.lastClickAt >= windowMillis -> {
                    val openId = nextOpenId.incrementAndGet()
                    decision = Decision.Accept(openId)
                    Run(lastClickAt = now, openId = openId, opening = true, notified = false, owed = false)
                }

                run.notified || run.owed -> {
                    decision = Decision.Refuse
                    run.copy(lastClickAt = now)
                }

                run.opening -> {
                    decision = Decision.Refuse
                    run.copy(lastClickAt = now, owed = true)
                }

                else -> {
                    decision = Decision.RefuseAndNotify
                    run.copy(lastClickAt = now, notified = true)
                }
            }
        }
        return decision
    }

    /**
     * Ends the open of the accepted click [openId] of [playerId] on [crateId]. [opened] is true when the crate opened,
     * and false when the open failed or did not run; then the caller reports the failure, or the click opened nothing,
     * and the later refused clicks of the run stay silent. Returns true when a refused click of the run is owed the
     * already-opening message, which the caller then sends. Does nothing and returns false when [openId] is not the
     * open of the current run or has already ended.
     */
    fun finishOpen(playerId: UUID, crateId: String, openId: Long, opened: Boolean): Boolean {
        var owed = false
        runs.computeIfPresent(RunKey(playerId, crateId)) { _, run ->
            if (run.openId != openId || !run.opening) return@computeIfPresent run
            owed = opened && run.owed
            run.copy(opening = false, notified = run.notified || run.owed || !opened, owed = false)
        }
        return owed
    }

    /** Drops the state of [playerId]. */
    fun forget(playerId: UUID) {
        runs.keys.removeIf { it.playerId == playerId }
    }

    private data class RunKey(val playerId: UUID, val crateId: String)

    private data class Run(
        val lastClickAt: Long,
        val openId: Long,
        val opening: Boolean,
        val notified: Boolean,
        val owed: Boolean,
    )

    private val runs = ConcurrentHashMap<RunKey, Run>()

    private val nextOpenId = AtomicLong()

    companion object {
        /** Longer than the 200 ms between the repeats of a held right-click, with room for network jitter. */
        const val DEFAULT_WINDOW_MILLIS: Long = 500L
    }
}
