package so.alaz.slate.display

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.World
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import so.alaz.taffy.platform.Scheduler

class DisplayServiceRegionTest {
    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `work at a location in a loaded world runs on the region thread owning it`() = runTest {
        val world = world(loaded = true)
        val location = Location(world, 8.0, 64.0, 8.0)
        every { world.getNearbyEntities(location, 4.0, 4.0, 4.0) } returns emptyList()
        val scheduler = mockk<Scheduler>()
        every { scheduler.region(any(), any()) } answers {
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }

        service(scheduler, this).cleanupStaleDisplaysNear(location, 4.0)

        verify(exactly = 1) { scheduler.region(location, any()) }
        verify(exactly = 1) { world.getNearbyEntities(location, 4.0, 4.0, 4.0) }
    }

    @Test
    fun `work at a location in an unloaded world is dropped before it reaches the scheduler`() = runTest {
        val world = world(loaded = false)
        val location = Location(world, 8.0, 64.0, 8.0)
        val scheduler = mockk<Scheduler>()
        every { scheduler.region(any(), any()) } throws IllegalArgumentException("World unloaded")

        service(scheduler, this).cleanupStaleDisplaysNear(location, 4.0)

        verify(exactly = 0) { scheduler.region(any(), any()) }
        verify(exactly = 0) { world.getNearbyEntities(any(), any(), any(), any()) }
    }

    /** A world that [Bukkit.getWorld] finds by its id when [loaded]. */
    private fun world(loaded: Boolean): World {
        mockkStatic(Bukkit::class)
        val id = UUID.randomUUID()
        val world = mockk<World>()
        every { world.uid } returns id
        every { Bukkit.getWorld(id) } returns if (loaded) world else null
        return world
    }

    private fun service(scheduler: Scheduler, scope: CoroutineScope) = DisplayService(
        scheduler = scheduler,
        crateManager = mockk(),
        anchorService = mockk(),
        factory = mockk(),
        pluginScope = scope,
        renderLine = Component::text,
    )
}
