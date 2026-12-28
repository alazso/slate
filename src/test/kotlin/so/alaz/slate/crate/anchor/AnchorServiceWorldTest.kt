package so.alaz.slate.crate.anchor

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.slate.storage.StorageService

class AnchorServiceWorldTest {
    private val storage = mockk<StorageService>()
    private var stored = listOf<CrateAnchor>()

    init {
        coEvery { storage.listCrateAnchors() } answers { stored }
    }

    @Test
    fun `after a restart the anchors of a world loaded later open once it loads`() = runTest {
        stored = listOf(
            CrateAnchor("gold", "minecraft:arena", 10, 64, 10),
            CrateAnchor("vote", "minecraft:arena", 12, 64, 10),
        )
        val restarted = AnchorService(storage)
        restarted.warmCache()

        val arena = world("minecraft:arena")

        assertEquals("gold", restarted.crateIdAtCached(arena, 10, 64, 10))
        assertEquals("vote", restarted.crateIdAtCached(arena, 12, 64, 10))
        assertNull(restarted.crateIdAtCached(world("minecraft:lobby"), 10, 64, 10))
    }

    @Test
    fun `a world that loads caches the anchors stored in it and drops those no longer stored`() = runTest {
        stored = listOf(
            CrateAnchor("gold", "minecraft:arena", 10, 64, 10),
            CrateAnchor("gold", "minecraft:lobby", 0, 64, 0),
        )
        val anchors = AnchorService(storage)
        anchors.warmCache()
        stored = listOf(
            CrateAnchor("vote", "minecraft:arena", 20, 64, 20),
        )

        anchors.warmWorld("minecraft:arena")

        val arena = world("minecraft:arena")
        assertNull(anchors.crateIdAtCached(arena, 10, 64, 10))
        assertEquals("vote", anchors.crateIdAtCached(arena, 20, 64, 20))
        assertEquals("gold", anchors.crateIdAtCached(world("minecraft:lobby"), 0, 64, 0))
    }

    @Test
    fun `an anchor whose world is not loaded is removed from storage and the cache by its world key`() = runTest {
        stored = listOf(
            CrateAnchor("gold", "minecraft:gone", 10, 64, 10),
            CrateAnchor("gold", "minecraft:lobby", 0, 64, 0),
        )
        coEvery { storage.removeCrateAnchor("minecraft:gone", 10, 64, 10) } returns true
        coEvery { storage.removeCrateAnchor("minecraft:gone", 11, 64, 10) } returns false
        val anchors = AnchorService(storage)
        anchors.warmCache()

        assertTrue(anchors.removeAnchor("minecraft:gone", 10, 64, 10))
        assertFalse(anchors.removeAnchor("minecraft:gone", 11, 64, 10))

        coVerify(exactly = 1) { storage.removeCrateAnchor("minecraft:gone", 10, 64, 10) }
        assertNull(anchors.crateIdAtCached(world("minecraft:gone"), 10, 64, 10))
        assertEquals("gold", anchors.crateIdAtCached(world("minecraft:lobby"), 0, 64, 0))
    }

    private fun world(key: String): World {
        val world = mockk<World>()
        every { world.key } returns checkNotNull(NamespacedKey.fromString(key))
        return world
    }
}
