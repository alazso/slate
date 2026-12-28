package so.alaz.slate.display

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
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
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.taffy.platform.Scheduler

class DisplayServiceRemoveCrateTest {
    private val worldKey = NamespacedKey.minecraft("world")
    private val scheduler = mockk<Scheduler>()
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
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `the displays of the crate near each of its anchors are removed on the region thread owning the anchor`() = runTest {
        val world = world()
        val first = CrateAnchor(crateId = "alpha", worldKey = worldKey.asString(), x = 3, y = 64, z = 5)
        val second = CrateAnchor(crateId = "alpha", worldKey = worldKey.asString(), x = 700, y = 70, z = -40)
        val firstCenter = Location(world, 3.5, 64.5, 5.5)
        val secondCenter = Location(world, 700.5, 70.5, -39.5)
        val alphaText = display(crate = "alpha")
        val alphaItem = display(crate = "alpha")
        val beta = display(crate = "beta")
        val other = mockk<Entity>(relaxed = true)
        every { other.persistentDataContainer } returns container(owned = false, crate = null)
        every { other.scoreboardTags } returns mutableSetOf()
        every { world.getNearbyEntities(firstCenter, 4.0, 4.0, 4.0) } returns listOf(alphaText, beta, other)
        every { world.getNearbyEntities(secondCenter, 4.0, 4.0, 4.0) } returns listOf(alphaItem)

        service(this).removeCrateDisplays("alpha", listOf(first, second))

        assertEquals(listOf(firstCenter, secondCenter), regions.toList())
        assertEquals(listOf(true, true), regionsQueuedFromGlobal.toList())
        verify(exactly = 1) { alphaText.remove() }
        verify(exactly = 1) { alphaItem.remove() }
        verify(exactly = 0) { beta.remove() }
        verify(exactly = 0) { other.remove() }
    }

    @Test
    fun `an anchor whose world is not loaded is skipped`() = runTest {
        world()
        val unloaded = CrateAnchor(crateId = "alpha", worldKey = "minecraft:gone", x = 0, y = 64, z = 0)
        every { Bukkit.getWorld(NamespacedKey.minecraft("gone")) } returns null

        service(this).removeCrateDisplays("alpha", listOf(unloaded))

        assertEquals(emptyList<Location>(), regions.toList())
    }

    @Test
    fun `a crate with no anchors queues no global task`() = runTest {
        world()

        service(this).removeCrateDisplays("alpha", emptyList())

        verify(exactly = 0) { scheduler.global(any()) }
    }

    /** A display entity Slate drew for the anchors of [crate]. */
    private fun display(crate: String): Entity {
        val entity = mockk<Entity>(relaxed = true)
        every { entity.persistentDataContainer } returns container(owned = true, crate = crate)
        every { entity.scoreboardTags } returns mutableSetOf("slate_display")
        return entity
    }

    private fun container(owned: Boolean, crate: String?): PersistentDataContainer {
        val container = mockk<PersistentDataContainer>()
        every { container.has(ownedKey, PersistentDataType.BYTE) } returns owned
        every { container.get(ownerTypeKey, PersistentDataType.STRING) } returns crate?.let { "crate" }
        every { container.get(ownerIdKey, PersistentDataType.STRING) } returns crate
        return container
    }

    /**
     * A loaded world under [worldKey]. The scheduler runs a global task and a region task at once, and records the
     * location of each region task and whether it was queued from a global task.
     */
    private fun world(): World {
        mockkStatic(Bukkit::class)
        val world = mockk<World>()
        val id = UUID.randomUUID()
        every { world.key } returns worldKey
        every { world.uid } returns id
        every { Bukkit.getWorld(worldKey) } returns world
        every { Bukkit.getWorld(id) } returns world
        every { scheduler.region(any(), any()) } answers {
            regions += firstArg<Location>()
            regionsQueuedFromGlobal += onGlobalThread
            secondArg<Runnable>().run()
            mockk(relaxed = true)
        }
        every { scheduler.global(any()) } answers {
            onGlobalThread = true
            try {
                firstArg<Runnable>().run()
            } finally {
                onGlobalThread = false
            }
            true
        }
        return world
    }

    private fun service(scope: CoroutineScope) = DisplayService(
        scheduler = scheduler,
        crateManager = mockk(),
        anchorService = mockk(),
        factory = mockk(),
        pluginScope = scope,
        renderLine = Component::text,
    )
}
