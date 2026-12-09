package so.alaz.slate.util

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job

private const val COROUTINE_SOURCE = "coroutine"

private val uncaughtCoroutineErrors = CoroutineExceptionHandler { context, error ->
    val name = context[CoroutineName]?.name ?: "unnamed"
    LogUtil.unhandled(COROUTINE_SOURCE, "Uncaught error in coroutine $name", error)
}

/**
 * The scope Slate's coroutines run in, with [job] as its job and [Dispatchers.IO] as its dispatcher. An error that
 * no coroutine launched in the scope catches is logged with its stack trace and reported as unhandled under the
 * source `coroutine`.
 */
fun createPluginScope(job: Job): CoroutineScope =
    CoroutineScope(job + Dispatchers.IO + CoroutineName("Slate") + uncaughtCoroutineErrors)
