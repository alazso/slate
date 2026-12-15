package so.alaz.slate.display

import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Entity
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.taffy.platform.Scheduler

class DisplayServiceReconcileTest {
    private val worldKey = NamespacedKey.minecraft("world")
    private val crateManager = mockk<CrateManager>()
    private val anchorService = mockk<AnchorService>()
    private val factory = mockk<DisplayFactory>()
    private val scheduler = mockk<Scheduler>()
    private val regions = mutableListOf<Location>()
    private val chunkChecks = mutableListOf<Boolean>()
    private val regionsQueuedFromGlobal = mutableListOf<Boolean>()
    private val globalTasks = ArrayDeque<Runnable>()
    private var queueGlobalTasks = false
    private var onRegionThread = false
    private var onGlobalThread = false

    @AfterEach
    fun tearDown() {
        clearAllMocks()
        unmockkAll()
    }

    @Test
    fun `reconcile chunk skips unloaded anchor chunks`() = runTest {
        val world = world(chunkLoaded = false)
        coEvery { anchorService.allAnchors() } returns listOf(
            CrateAnchor(crateId = "astral", worldKey = worldKey.asString(), x = 0, y = 64, z = 0),
        )

        service(this).reconcileChunk(world, 0, 0)
        testScheduler.advanceUntilIdle()

        io.mockk.verify(exactly = 0) { crateManager.byId(any()) }
    }

    @Test
    fun `reconcile chunk only checks anchors in target chunk`() = runTest {
        val world = world(chunkLoaded = true)
        coEvery { anchorService.allAnchors() } returns listOf(
            CrateAnchor(crateId = "match", worldKey = worldKey.asString(), x = 0, y = 64, z = 0),
            CrateAnchor(crateId = "other-chunk", worldKey = worldKey.asString(), x = 64, y = 64, z = 64),
            CrateAnchor(crateId = "other-world", worldKey = NamespacedKey.minecraft("nether").asString(), x = 0, y = 64, z = 0),
        )
        every { crateManager.byId("match") } returns mockk(relaxed = true)
        every { factory.crateDisplay(any(), any()) } returns null

        service(this).reconcileChunk(world, 0, 0)
        testScheduler.advanceUntilIdle()

        io.mockk.verify(exactly = 1) { crateManager.byId("match") }
        io.mockk.verify(exactly = 0) { crateManager.byId("other-chunk") }
    }

    @Test
    fun `each anchor is reconciled on the region thread owning its block`() = runTest {
        val world = world(chunkLoaded = true)
        coEvery { anchorService.allAnchors() } returns listOf(
            CrateAnchor(crateId = "first", worldKey = worldKey.asString(), x = 3, y = 64, z = 5),
            CrateAnchor(crateId = "second", worldKey = worldKey.asString(), x = 700, y = 70, z = -40),
        )
        every { crateManager.byId(any()) } returns null

        service(this).reconcileWorld(world)
        testScheduler.advanceUntilIdle()

        assertEquals(
            listOf(Location(world, 3.0, 64.0, 5.0), Location(world, 700.0, 70.0, -40.0)),
            regions.toList(),
        )
        assertEquals(listOf(true, true), regionsQueuedFromGlobal.toList())
        assertEquals(listOf(true, true), chunkChecks.toList())
    }

    @Test
    fun `a reload spawns anchor displays only after the stale display cleanup of their chunk`() = runTest {
        val world = world(chunkLoaded = true)
        queueGlobalTasks = true
        val events = mutableListOf<String>()
        val chunk = mockk<Chunk>()
        every { chunk.x } returns 0
        every { chunk.z } returns 0
        every { chunk.entities } answers {
            events += "cleanup"
            emptyArray<Entity>()
        }
        every { world.loadedChunks } returns arrayOf(chunk)
        every { world.minHeight } returns -64
        every { Bukkit.getWorlds() } returns listOf(world)
        every { world.isChunkLoaded(any(), any()) } answers {
            events += "spawn"
            true
        }
        coEvery { anchorService.allAnchors() } returns listOf(
            CrateAnchor(crateId = "astral", worldKey = worldKey.asString(), x = 3, y = 64, z = 5),
        )
        every { crateManager.byId(any()) } returns null

        service(this).reloadDisplays()
        testScheduler.advanceUntilIdle()
        while (globalTasks.isNotEmpty()) {
            globalTasks.removeFirst().run()
        }

        assertEquals(listOf("cleanup", "spawn"), events)
    }

    /**
     * A loaded world under [worldKey] whose chunks are loaded when [chunkLoaded]. The scheduler runs a region task at
     * once, and each chunk check records whether it ran inside one. A global task runs at once, or is added to
     * [globalTasks] when [queueGlobalTasks] is set.
     */
    private fun world(chunkLoaded: Boolean): World {
        mockkStatic(Bukkit::class)
        val world = mockk<World>()
        val id = UUID.randomUUID()
        every { world.key } returns worldKey
        every { world.uid } returns id
        every { world.isChunkLoaded(any(), any()) } answers {
            chunkChecks += onRegionThread
            chunkLoaded
        }
        every { Bukkit.getWorld(worldKey) } returns world
        every { Bukkit.getWorld(id) } returns world
        every { scheduler.region(any(), any()) } answers {
            regions += firstArg<Location>()
            regionsQueuedFromGlobal += onGlobalThread
            onRegionThread = true
            try {
                secondArg<Runnable>().run()
            } finally {
                onRegionThread = false
            }
            mockk(relaxed = true)
        }
        every { scheduler.global(any()) } answers {
            val task = firstArg<Runnable>()
            val run = Runnable {
                onGlobalThread = true
                try {
                    task.run()
                } finally {
                    onGlobalThread = false
                }
            }
            if (queueGlobalTasks) globalTasks.addLast(run) else run.run()
            true
        }
        return world
    }

    private fun service(scope: CoroutineScope) = DisplayService(
        pluginScope = scope,
        scheduler = scheduler,
        crateManager = crateManager,
        anchorService = anchorService,
        factory = factory,
        renderLine = Component::text,
    )
}
