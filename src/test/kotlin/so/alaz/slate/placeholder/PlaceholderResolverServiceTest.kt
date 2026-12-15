package so.alaz.slate.placeholder

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.time.Duration
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import org.bukkit.Material
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.key.KeyService
import so.alaz.slate.storage.StorageService
import so.alaz.slate.storage.TaffyStorage

class PlaceholderResolverServiceTest {
    @AfterEach
    fun teardown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `resolves keys for online player with crate`() {
        val player = mockk<Player>()
        val keyService = mockk<KeyService>()
        val storage = mockk<StorageService>()
        val crateManager = mockk<CrateManager>()
        val crate = testCrate("astral")
        val uuid = UUID.randomUUID()

        every { player.uniqueId } returns uuid
        every { crateManager.byId("astral") } returns crate
        coEvery { keyService.getVirtualKeys(uuid, "astral") } returns 7
        coEvery { keyService.countKeys(player, crate, so.alaz.slate.key.KeyType.Physical) } returns 3

        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.keyService() } returns keyService
        every { SlateAPI.storageService() } returns storage

        val resolver = PlaceholderResolverService()
        assertEquals("10", resolver.resolve(player, "keys:astral"))
    }

    @Test
    fun `returns fallback for unknown crate and offline context`() {
        val crateManager = mockk<CrateManager>()

        every { crateManager.byId(any()) } returns null

        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.keyService() } returns null
        every { SlateAPI.storageService() } returns null

        val resolver = PlaceholderResolverService()
        assertEquals(null, resolver.resolve(null, "keys_astral"))
        assertEquals("N/A", resolver.resolve(mockk(), "keys:unknown"))
    }

    @Test
    fun `does not wait for a restore, giving a cached value or N A in its place`() {
        val player = mockk<Player>()
        val storage = mockk<StorageService>()
        val crateManager = mockk<CrateManager>()
        val crate = testCrate("astral")
        val uuid = UUID.randomUUID()
        var restoring = false
        val restoreRunning: suspend () -> Unit = {
            if (restoring && currentCoroutineContext()[TaffyStorage.NoRestoreWait] != null) {
                throw TaffyStorage.RestoreRunningException()
            }
        }

        every { player.uniqueId } returns uuid
        every { crateManager.byId("astral") } returns crate
        coEvery { storage.countTotalOpens("astral") } coAnswers {
            restoreRunning()
            4
        }
        coEvery { storage.getPityCount(uuid, "astral") } coAnswers {
            restoreRunning()
            2
        }

        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.storageService() } returns storage

        val resolver = PlaceholderResolverService(cacheTtl = Duration.ofMillis(-1))
        assertEquals("4", resolver.resolve(player, "crate_open_total:astral"))
        assertEquals("2", resolver.resolve(player, "pity:astral"))
        restoring = true
        assertEquals("4", resolver.resolve(player, "crate_open_total:astral"))
        assertEquals("N/A", resolver.resolve(player, "pity:astral"))
        coVerify(exactly = 2) { storage.countTotalOpens("astral") }
    }

    private fun testCrate(id: String): CrateDefinition =
        CrateDefinition(
            id = id,
            name = "Astral",
            keyDefinition = KeyDefinition(
                name = "Key",
                lore = emptyList(),
                material = Material.TRIPWIRE_HOOK,
                customModelData = emptyList(),
                customItemId = null,
                provider = KeyProvider.Vanilla,
                providerItemId = null,
                glowing = false,
            ),
            prizes = emptyList(),
        )
}
