package so.alaz.slate.scheduler

import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class PlayerDispatchTest {
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player> {
        every { uniqueId } returns playerId
    }
    private val online: (UUID) -> Player? = { id -> player.takeIf { id == playerId } }

    @Test
    fun `runs the task on the player's thread and returns its result`() = runTest {
        val dispatcher = FakeDispatcher()

        val result = dispatcher.runForPlayer(player, online) { 42 }

        assertEquals(42, result)
        assertEquals(listOf(ThreadTag.entity(playerId)), dispatcher.tags())
    }

    @Test
    fun `rethrows what the task throws`() = runTest {
        val dispatcher = FakeDispatcher()
        val failure = IllegalStateException("task failed")

        val thrown = runCatching { dispatcher.runForPlayer<Int>(player, online) { throw failure } }.exceptionOrNull()

        assertEquals(failure, thrown)
    }

    @Test
    fun `a refused task never runs and throws entity unavailable`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val runs = AtomicInteger()

        val thrown = runCatching { dispatcher.runForPlayer(player, online) { runs.incrementAndGet() } }.exceptionOrNull()

        assertTrue(thrown is EntityUnavailableException) { "$thrown" }
        assertEquals(playerId, (thrown as EntityUnavailableException).id())
        assertEquals(0, runs.get())
    }

    @Test
    fun `a waiting coroutine resumes with entity unavailable when the queued task is refused`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val runs = AtomicInteger()

        val waiting = async { runCatching { dispatcher.runForPlayer(player, online) { runs.incrementAndGet() } } }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        assertFalse(waiting.isCompleted)

        dispatcher.refuse()

        assertTrue(waiting.await().exceptionOrNull() is EntityUnavailableException)
        assertEquals(0, runs.get())
    }

    @Test
    fun `a task for a player who left and rejoined does not run and throws entity unavailable`() = runTest {
        val dispatcher = FakeDispatcher()
        val rejoined = mockk<Player> {
            every { uniqueId } returns playerId
        }
        val runs = AtomicInteger()

        val thrown = runCatching {
            dispatcher.runForPlayer(player, onlinePlayer = { rejoined }) { runs.incrementAndGet() }
        }.exceptionOrNull()

        assertTrue(thrown is EntityUnavailableException) { "$thrown" }
        assertEquals(playerId, (thrown as EntityUnavailableException).id())
        assertEquals(0, runs.get())
    }

    @Test
    fun `a task for a player who left before it runs does not run and throws entity unavailable`() = runTest {
        val dispatcher = FakeDispatcher()
        val runs = AtomicInteger()

        val thrown = runCatching {
            dispatcher.runForPlayer(player, onlinePlayer = { null }) { runs.incrementAndGet() }
        }.exceptionOrNull()

        assertTrue(thrown is EntityUnavailableException) { "$thrown" }
        assertEquals(0, runs.get())
    }

    @Test
    fun `a coroutine cancelled before the task starts throws and the task never runs`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val runs = AtomicInteger()
        var failure: Throwable? = null

        val waiting = async {
            try {
                dispatcher.runForPlayer(player, online) { runs.incrementAndGet() }
            } catch (thrown: Throwable) {
                failure = thrown
                throw thrown
            }
        }
        testScheduler.runCurrent()
        waiting.cancel()
        waiting.join()
        dispatcher.runHeld()

        assertTrue(failure is CancellationException) { "$failure" }
        assertEquals(0, runs.get())
    }

    @Test
    fun `a coroutine cancelled after the task started returns what the task returned`() = runTest {
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val runs = AtomicInteger()
        var returned: Int? = null

        val waiting = async {
            returned = dispatcher.runForPlayer(player, online) { runs.incrementAndGet() }
        }
        testScheduler.runCurrent()
        dispatcher.runHeld()
        waiting.cancel()
        waiting.join()

        assertEquals(1, runs.get())
        assertEquals(1, returned)
    }

    @Test
    fun `a coroutine cancelled before the call throws without dispatching the task`() = runTest {
        val dispatcher = FakeDispatcher()
        val runs = AtomicInteger()
        var failure: Throwable? = null

        launch {
            currentCoroutineContext().job.cancel()
            failure = runCatching { dispatcher.runForPlayer(player, online) { runs.incrementAndGet() } }.exceptionOrNull()
        }.join()

        assertTrue(failure is CancellationException) { "$failure" }
        assertEquals(0, runs.get())
        assertEquals(emptyList<ThreadTag>(), dispatcher.tags())
    }
}
