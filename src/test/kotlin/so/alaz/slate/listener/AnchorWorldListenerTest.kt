package so.alaz.slate.listener

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.display.DisplayService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports

class AnchorWorldListenerTest {
    private val anchors = mockk<AnchorService>()
    private val displays = mockk<DisplayService>(relaxed = true)
    private val world = mockk<World>().also { every { it.key } returns NamespacedKey.minecraft("arena") }

    @AfterEach
    fun tearDown() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `a world that loads reads its anchors again and attaches their displays`() = runTest {
        coEvery { anchors.warmWorld(any()) } just runs

        AnchorWorldListener(anchors, displays, this).onWorldLoad(WorldLoadEvent(world))
        testScheduler.advanceUntilIdle()

        coVerify(exactly = 1) { anchors.warmWorld("minecraft:arena") }
        verify(exactly = 1) { displays.reconcileWorld(world) }
    }

    @Test
    fun `a world that unloads detaches its displays and keeps its cached anchors`() = runTest {
        AnchorWorldListener(anchors, displays, this).onWorldUnload(WorldUnloadEvent(world))
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { displays.detachWorld(world) }
        coVerify(exactly = 0) { anchors.warmWorld(any()) }
    }

    @Test
    fun `the displays attach when the anchors of a world that loads cannot be read`() = runTest {
        val reported = mutableListOf<String>()
        LogUtil.init(
            Logger.getAnonymousLogger().apply { useParentHandlers = false },
            ErrorReports().apply { install { source, _ -> reported += source } },
        )
        coEvery { anchors.warmWorld(any()) } throws IllegalStateException("database is down")

        AnchorWorldListener(anchors, displays, this).onWorldLoad(WorldLoadEvent(world))
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { displays.reconcileWorld(world) }
        assertEquals(listOf("anchor.cache"), reported)
    }
}
