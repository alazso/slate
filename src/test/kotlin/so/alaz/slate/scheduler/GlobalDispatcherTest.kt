package so.alaz.slate.scheduler

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class GlobalDispatcherTest {
    @Test
    fun `runs a block through the dispatcher on the global region thread`() = runBlocking {
        val dispatcher = FakeDispatcher()

        val value = withContext(GlobalDispatcher(dispatcher)) { "on the global region thread" }

        assertEquals("on the global region thread", value)
        assertEquals(listOf(ThreadTag.GLOBAL), dispatcher.tags())
    }

    @Test
    fun `a refused block cancels the coroutine, which resumes and ends`() = runBlocking {
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val reached = CopyOnWriteArrayList<String>()

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            reached += "before"
            withContext(GlobalDispatcher(dispatcher)) {
                reached += "on the global region thread"
            }
            reached += "after"
        }
        withTimeout(5.seconds) { job.join() }

        assertTrue(job.isCancelled)
        assertEquals(listOf("before"), reached.toList())
        assertEquals(listOf(ThreadTag.GLOBAL), dispatcher.tags())
    }

    @Test
    fun `a caller waiting on a refused block sees the cancellation`() = runBlocking {
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()

        val failure = withTimeout(5.seconds) {
            runCatching { withContext(GlobalDispatcher(dispatcher)) { "never" } }.exceptionOrNull()
        }

        assertTrue(failure is CancellationException) { "$failure" }
    }

    @Test
    fun `a queued block refused before it starts cancels the waiting coroutine`() = runBlocking {
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val reached = CopyOnWriteArrayList<String>()

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(GlobalDispatcher(dispatcher)) {
                reached += "on the global region thread"
            }
            reached += "after"
        }
        assertEquals(1, dispatcher.held())
        assertFalse(job.isCompleted)

        dispatcher.refuse()
        withTimeout(5.seconds) { job.join() }

        assertTrue(job.isCancelled)
        assertEquals(emptyList<String>(), reached.toList())
    }
}
