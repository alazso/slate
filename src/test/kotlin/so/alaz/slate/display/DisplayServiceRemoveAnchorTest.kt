package so.alaz.slate.display

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.SlateKeys
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.taffy.platform.Scheduler

/**
 * [DisplayService.removeAnchorDisplay] removes the hologram of one anchor on the region thread owning its block, then
 * draws the displays again, and does nothing for an anchor whose world is not loaded.
 */
class DisplayServiceRemoveAnchorTest {
    private val worldKey = NamespacedKey.minecraft("world")
    private val scheduler = mockk<Scheduler>()
    private val anchorService = mockk<AnchorService>()
    private val regions = mutableListOf<Location>()
    private val regionsQueuedFromGlobal = mutableListOf<Boolean>()
    private var onGlobalThread = false

    private val ownedKey = NamespacedKey("slatetest", "display_owned")
    private val ownerTypeKey = NamespacedKey("slatetest", "display_owner_type")
    private val ownerIdKey = NamespacedKey("slatetest", "display_owner_id")

    /** Stubs the display keys of [SlateKeys], which is left uninitialized for the tests that initialize it. */
    @BeforeEach
    fun stubKeys() {
        mockkObject(SlateKeys)
        every { SlateKeys.DISPLAY_OWNED } returns ownedKey
        every { SlateKeys.DISPLAY_OWNER_TYPE } returns ownerTypeKey
        every { SlateKeys.DISPLAY_OWNER_ID } returns ownerIdKey
        coEvery { anchorService.allAnchors() } returns emptyList()
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `the hologram of the anchor is removed on the region thread owning its block and the displays drawn again`() = runTest {
        val world = world()
        val anchor = CrateAnchor(crateId = "alpha", worldKey = worldKey.asString(), x = 3, y = 64, z = 5)
        val center = Location(world, 3.5, 64.5, 5.5)
        val alpha = display(crate = "alpha")
        val beta = display(crate = "beta")
        every { world.getNearbyEntities(center, 4.0, 4.0, 4.0) } returns listOf(alpha, beta)

        service(this).removeAnchorDisplay(anchor)
        advanceUntilIdle()

        assertEquals(listOf(center), regions.toList())
        assertEquals(listOf(true), regionsQueuedFromGlobal.toList())
        verify(exactly = 1) { alpha.remove() }
        verify(exactly = 0) { beta.remove() }
        coVerify(exactly = 1) { anchorService.allAnchors() }
    }

    @Test
    fun `an anchor whose world is not loaded removes nothing and draws nothing again`() = runTest {
        world()
        val anchor = CrateAnchor(crateId = "alpha", worldKey = "minecraft:gone", x = 0, y = 64, z = 0)
        every { Bukkit.getWorld(NamespacedKey.minecraft("gone")) } returns null

        service(this).removeAnchorDisplay(anchor)
        advanceUntilIdle()

        assertEquals(emptyList<Location>(), regions.toList())
        verify(exactly = 1) { scheduler.global(any()) }
        coVerify(exactly = 0) { anchorService.allAnchors() }
    }

    /** A display entity Slate drew for the anchors of [crate]. */
    private fun display(crate: String): Entity {
        val entity = mockk<Entity>(relaxed = true)
        val container = mockk<PersistentDataContainer>()
        every { container.has(ownedKey, PersistentDataType.BYTE) } returns true
        every { container.get(ownerTypeKey, PersistentDataType.STRING) } returns "crate"
        every { container.get(ownerIdKey, PersistentDataType.STRING) } returns crate
        every { entity.persistentDataContainer } returns container
        every { entity.scoreboardTags } returns mutableSetOf("slate_display")
        return entity
    }

    /**
     * A loaded world under [worldKey] with no loaded chunk. The scheduler runs a global task and a region task at once,
     * and records the location of each region task and whether it was queued from a global task.
     */
    private fun world(): World {
        mockkStatic(Bukkit::class)
        val world = mockk<World>()
        val id = UUID.randomUUID()
        every { world.key } returns worldKey
        every { world.uid } returns id
        every { world.loadedChunks } returns emptyArray<Chunk>()
        every { Bukkit.getWorld(worldKey) } returns world
        every { Bukkit.getWorld(id) } returns world
        every { Bukkit.getWorlds() } returns listOf(world)
        every { scheduler.region(any(), any()) } answers {
            regions += firstArg<Location>()
            regionsQueuedFromGlobal += onGlobalThread
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { scheduler.global(any()) } answers {
            val outer = onGlobalThread
            onGlobalThread = true
            try {
                firstArg<Runnable>().run()
            } finally {
                onGlobalThread = outer
            }
            true
        }
        return world
    }

    private fun service(scope: CoroutineScope) = DisplayService(
        scheduler = scheduler,
        crateManager = mockk(),
        anchorService = anchorService,
        factory = mockk(),
        pluginScope = scope,
        renderLine = Component::text,
    )
}
