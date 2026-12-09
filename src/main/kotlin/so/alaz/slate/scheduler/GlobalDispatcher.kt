package so.alaz.slate.scheduler

import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.function.Supplier
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.ThreadTag

/**
 * Runs coroutines on the global region thread through [Dispatcher.dispatch] with [ThreadTag.GLOBAL].
 *
 * When the dispatcher refuses a block, because Slate is not enabled or because [Scheduler.close] ran before the
 * block started, the job of the coroutine is cancelled and the block runs on [Dispatchers.IO], so the coroutine
 * resumes there and ends with a [CancellationException] instead of waiting for good.
 *
 * On Folia the global region thread owns no chunk and no entity.
 */
class GlobalDispatcher(private val dispatcher: Dispatcher) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        dispatcher.dispatch(ThreadTag.GLOBAL, Supplier { block.run() }).whenComplete { _, failure ->
            when (failure) {
                null -> Unit
                is RejectedExecutionException -> {
                    context.cancel(CancellationException("Slate is disabling, so the global region thread takes no work"))
                    Dispatchers.IO.dispatch(context, block)
                }
                else -> LogUtil.unhandled(SOURCE, "A coroutine failed on the global region thread", failure)
            }
        }
    }

    override fun toString(): String = "GlobalDispatcher"

    private companion object {
        const val SOURCE = "scheduler.global"
    }
}
