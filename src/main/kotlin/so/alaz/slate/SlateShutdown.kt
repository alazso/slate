package so.alaz.slate

import java.time.Duration
import java.util.logging.Logger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import so.alaz.slate.display.DisplayService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.key.KeyGives
import so.alaz.slate.opening.OpeningPipeline
import so.alaz.slate.player.ClaimService
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.metrics.Metrics
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.Shutdown

/** How long the disabling thread waits, in all, for the running crate openings and prize claims before storage closes. */
internal val SETTLE_WAIT: Duration = Duration.ofSeconds(5)

/**
 * Disables Slate's parts in the order Taffy documents: the PlaceholderAPI expansion, the placeholder cache through
 * [clearPlaceholders], the asks of [prompts], the open menus, the crate displays, the scheduler, the running crate openings, the running
 * prize claims, the running deliveries of queued physical key gives, the custom item integrations through
 * [closeCustomItems], storage, [scope], then [metrics]. A part that is null was never built, and its step is skipped.
 * Each step runs through [Shutdown.closeQuietly], so a step that throws is logged as a warning with its stack trace and
 * reported under `shutdown`, and the next step still runs.
 *
 * Closing the menus ends every animation, and closing the scheduler fails every dispatch that has not started, so an
 * opening, claim or key delivery waiting on either resumes. The openings, claims and key deliveries steps refuse new
 * ones and wait up to [settleWait], in all, for the running ones to record their prizes and keys before storage closes. The storage step runs
 * [StorageService.shutdown] on the calling thread. The metrics step runs [Metrics.shutdown] last, so its final send
 * holds the errors the earlier steps reported; it waits up to 5 seconds for that send.
 */
internal fun shutDownSlate(
    logger: Logger,
    errors: ErrorReports,
    unregisterPlaceholders: () -> Unit,
    clearPlaceholders: () -> Unit,
    prompts: Prompts?,
    guiService: GuiService?,
    displayService: DisplayService?,
    scheduler: Scheduler?,
    openingPipeline: OpeningPipeline?,
    claimService: ClaimService?,
    keyGives: KeyGives?,
    closeCustomItems: () -> Unit,
    storageService: StorageService?,
    scope: Job,
    metrics: Metrics?,
    settleWait: Duration = SETTLE_WAIT,
) {
    fun step(what: String, run: () -> Unit) = Shutdown.closeQuietly(what, { run() }, logger, errors)

    step("unregister the PlaceholderAPI expansion", unregisterPlaceholders)
    step("clear the placeholder cache", clearPlaceholders)
    prompts?.let { step("end the prompts") { it.shutdown() } }
    guiService?.let { step("close the open menus") { it.closeAll() } }
    displayService?.let { step("remove the crate displays") { it.removeAllOwnedDisplaysImmediate() } }
    scheduler?.let { step("close the scheduler") { it.close() } }
    val settleDeadline = System.nanoTime() + settleWait.toNanos()
    openingPipeline?.let { pipeline ->
        step("wait for the running crate openings") {
            val running = pipeline.close(timeLeft(settleDeadline))
            if (running > 0) {
                LogUtil.warn("$running crate opening(s) still running as storage closes; their prizes may not be recorded")
            }
        }
    }
    claimService?.let { claims ->
        step("wait for the running prize claims") {
            val running = claims.close(timeLeft(settleDeadline))
            if (running > 0) {
                LogUtil.warn("$running pending prize claim(s) still running as storage closes; their pending prizes may be lost")
            }
        }
    }
    keyGives?.let { gives ->
        step("wait for the running key deliveries") {
            val running = gives.close(timeLeft(settleDeadline))
            if (running > 0) {
                LogUtil.warn(
                    "$running queued key delivery(ies) or give-all batch(es) still running as storage closes; " +
                        "/slate audit lists the keys of the deliveries",
                )
            }
        }
    }
    step("close the custom item integrations", closeCustomItems)
    storageService?.let { storage ->
        step("close storage") { runBlocking { storage.shutdown() } }
    }
    step("cancel the coroutine scope") { scope.cancel() }
    metrics?.let { step("shut down metrics") { it.shutdown() } }
}

private fun timeLeft(deadline: Long): Duration = Duration.ofNanos((deadline - System.nanoTime()).coerceAtLeast(0))
