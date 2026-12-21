package so.alaz.slate.key

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.EntityUnavailableException

class KeyGivesTest {
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player> {
        every { uniqueId } returns playerId
        every { name } returns "Steve"
    }
    private val crate = mockk<CrateDefinition> {
        every { id } returns "alpha"
        every { name } returns "<gold>Alpha"
    }
    private val keys = mockk<KeyService>(relaxed = true)
    private val storage = mockk<StorageService>(relaxed = true)
    private val told = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    private var inventoryFull = InventoryFull.DROP
    private var online: Player? = null

    private fun gives() = KeyGives(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        keyService = keys,
        storage = storage,
        identity = ServerIdentity("server-a"),
        crates = { id -> crate.takeIf { id == "alpha" } },
        onlinePlayer = { id -> online?.takeIf { id == playerId } },
        onlinePlayers = { listOfNotNull(online) },
        inventoryFull = { inventoryFull },
        loading = { true },
        notify = { _, key, values -> told += key to values },
    )

    @Test
    fun `a give to a full inventory drops the rest and tells the player what was given and dropped`() = runTest {
        coEvery { keys.deliverPhysicalKeys(player, crate, 5, InventoryFull.DROP) } returns PhysicalKeyDelivery(3, 2, 0)

        val given = gives().givePhysical(player, crate, 5, silent = false)

        assertEquals(PhysicalGive.Delivered(PhysicalKeyDelivery(3, 2, 0)), given)
        assertEquals(listOf(MessageKeys.KEYS_PHYSICAL_RECEIVED, MessageKeys.KEYS_PHYSICAL_DROPPED), told.map { it.first })
        assertEquals(listOf(3, 2), told.map { it.second["amount"] })
        assertEquals(OwnerText("<gold>Alpha"), told.first().second["crate"])
        coVerify(exactly = 0) { keys.giveVirtualKeys(any(), any(), any(), any()) }
    }

    @Test
    fun `with inventory-full virtual the rest arrives as virtual keys and the player is told so`() = runTest {
        inventoryFull = InventoryFull.VIRTUAL
        coEvery { keys.deliverPhysicalKeys(player, crate, 5, InventoryFull.VIRTUAL) } returns PhysicalKeyDelivery(1, 0, 4)

        gives().givePhysical(player, crate, 5, silent = false)

        coVerify(exactly = 1) { keys.giveVirtualKeys(playerId, "alpha", 4, true) }
        assertEquals(listOf(MessageKeys.KEYS_PHYSICAL_RECEIVED, MessageKeys.KEYS_OVERFLOW_VIRTUAL), told.map { it.first })
        assertEquals(4, told.last().second["amount"])
    }

    @Test
    fun `a silent give tells the player nothing`() = runTest {
        inventoryFull = InventoryFull.VIRTUAL
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } returns PhysicalKeyDelivery(1, 0, 1)
        val gives = gives()

        gives.givePhysical(player, crate, 2, silent = true)
        online = player
        gives.notifyVirtual(playerId, crate, 2, silent = true)

        assertEquals(emptyList<Pair<String, Map<String, Any?>>>(), told.toList())
    }

    @Test
    fun `overflow that cannot be credited as virtual keys fails the give after telling what arrived`() = runTest {
        inventoryFull = InventoryFull.VIRTUAL
        coEvery { keys.deliverPhysicalKeys(player, crate, 3, any()) } returns PhysicalKeyDelivery(1, 0, 2)
        coEvery { keys.giveVirtualKeys(playerId, "alpha", 2, true) } throws IllegalStateException("database down")

        assertThrows<IllegalStateException> { gives().givePhysical(player, crate, 3, silent = false) }

        assertEquals(listOf(MessageKeys.KEYS_PHYSICAL_RECEIVED), told.map { it.first })
    }

    @Test
    fun `a give whose player's thread takes no task is queued for the next join`() = runTest {
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws EntityUnavailableException(playerId)

        val given = gives().givePhysical(player, crate, 2, silent = true)

        assertEquals(PhysicalGive.Queued(null), given)
        coVerify(exactly = 1) { storage.queueKeyGive(QueuedKeyGive(playerId, "Steve", "alpha", 2, silent = true), null) }
        assertEquals(emptyList<Pair<String, Map<String, Any?>>>(), told.toList())
    }

    @Test
    fun `a give whose key item plugin is still loading is queued until it has loaded`() = runTest {
        val plugin = mockk<CustomItemPlugin>(relaxed = true)
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws ItemPluginLoadingException(plugin, "loading")

        assertEquals(PhysicalGive.Queued(plugin), gives().givePhysical(player, crate, 2, silent = false))
        coVerify(exactly = 1) { storage.queueKeyGive(any(), null) }
    }

    @Test
    fun `a store give records its transaction, queues under that record, and a repeat gives nothing`() = runTest {
        val delivery = KeyDelivery("tbx-1", playerId, "alpha", 2, KeyType.Physical)
        coEvery { storage.recordKeyDelivery(delivery, false) } returns true andThen false
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws EntityUnavailableException(playerId)
        val gives = gives()

        assertEquals(PhysicalGive.Queued(null), gives.givePhysical(player, crate, 2, silent = false, delivery = delivery))
        assertEquals(PhysicalGive.Repeated, gives.givePhysical(player, crate, 2, silent = false, delivery = delivery))

        coVerify(exactly = 1) { keys.deliverPhysicalKeys(any(), any(), any(), any()) }
        coVerify(exactly = 1) { storage.queueKeyGive(any(), null) }
        coVerify(exactly = 0) { storage.removeKeyDelivery(any(), any(), any()) }
    }

    @Test
    fun `a store give whose key cannot be built gives nothing and can run again`() = runTest {
        val delivery = KeyDelivery("tbx-2", playerId, "alpha", 2, KeyType.Physical)
        coEvery { storage.recordKeyDelivery(delivery, false) } returns true
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws CrateConfigException("no such item")

        assertThrows<CrateConfigException> { gives().givePhysical(player, crate, 2, silent = false, delivery = delivery) }

        coVerify(exactly = 1) { storage.removeKeyDelivery("tbx-2", playerId, "alpha") }
        coVerify(exactly = 0) { storage.queueKeyGive(any(), any()) }
    }

    @Test
    fun `a virtual give tells the online player and nobody when the player is offline`() {
        val gives = gives()

        gives.notifyVirtual(playerId, crate, 3, silent = false)
        online = player
        gives.notifyVirtual(playerId, crate, 3, silent = false)

        assertEquals(listOf(MessageKeys.KEYS_VIRTUAL_RECEIVED), told.map { it.first })
        assertEquals(3, told.single().second["amount"])
    }

    @Test
    fun `a queued give that meets a full inventory is removed in the same step as its delivery`() = runTest {
        online = player
        val queued = QueuedKeyGive(playerId, "Steve", "alpha", 2, silent = false, id = 7)
        coEvery { storage.hasQueuedKeyGives(playerId) } returns true andThen false
        coEvery { storage.takeQueuedKeyGives(playerId, any(), "server-a") } returns listOf(queued)
        coEvery { storage.settleQueuedKeyGive(7, any(), 0) } returns true
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, InventoryFull.DROP) } returns PhysicalKeyDelivery(0, 2, 0)
        val gives = gives()

        repeat(3) { gives.deliverQueued(player) }

        coVerify(exactly = 1) { keys.deliverPhysicalKeys(any(), any(), any(), any()) }
        coVerify(exactly = 1) { storage.settleQueuedKeyGive(7, match { it.startsWith("server-a:") }, 0) }
        coVerify(exactly = 0) { storage.releaseQueuedKeyGive(any(), any()) }
        assertEquals(listOf(MessageKeys.KEYS_PHYSICAL_DROPPED), told.map { it.first })
    }

    @Test
    fun `a queued give the player's thread refuses goes back to the queue with the rows after it`() = runTest {
        online = player
        val first = QueuedKeyGive(playerId, "Steve", "alpha", 2, silent = false, id = 1)
        val second = QueuedKeyGive(playerId, "Steve", "alpha", 3, silent = false, id = 2)
        coEvery { storage.hasQueuedKeyGives(playerId) } returns true
        coEvery { storage.takeQueuedKeyGives(playerId, any(), "server-a") } returns listOf(first, second)
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws EntityUnavailableException(playerId)

        gives().deliverQueued(player)

        coVerify(exactly = 1) { storage.releaseQueuedKeyGive(1, any()) }
        coVerify(exactly = 1) { storage.releaseQueuedKeyGive(2, any()) }
        coVerify(exactly = 0) { storage.settleQueuedKeyGive(any(), any(), any()) }
        coVerify(exactly = 0) { keys.deliverPhysicalKeys(player, crate, 3, any()) }
    }

    @Test
    fun `a queued give of a crate that is not loaded stays queued`() = runTest {
        online = player
        val unknown = QueuedKeyGive(playerId, "Steve", "gone", 2, silent = false, id = 4)
        coEvery { storage.hasQueuedKeyGives(playerId) } returns true
        coEvery { storage.takeQueuedKeyGives(playerId, any(), "server-a") } returns listOf(unknown)

        gives().deliverQueued(player)

        coVerify(exactly = 1) { storage.releaseQueuedKeyGive(4, any()) }
        coVerify(exactly = 0) { keys.deliverPhysicalKeys(any(), any(), any(), any()) }
    }

    @Test
    fun `a queued give whose delivery failed with an unknown outcome stays held and is not given back`() = runTest {
        online = player
        val queued = QueuedKeyGive(playerId, "Steve", "alpha", 2, silent = false, id = 9)
        coEvery { storage.hasQueuedKeyGives(playerId) } returns true
        coEvery { storage.takeQueuedKeyGives(playerId, any(), "server-a") } returns listOf(queued)
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, any()) } throws IllegalStateException("inventory threw")

        gives().deliverQueued(player)

        coVerify(exactly = 0) { storage.releaseQueuedKeyGive(any(), any()) }
        coVerify(exactly = 0) { storage.settleQueuedKeyGive(any(), any(), any()) }
    }

    @Test
    fun `no delivery starts once close has begun`() = runTest {
        online = player
        val gives = gives()

        assertEquals(0, gives.close(java.time.Duration.ZERO))
        gives.deliverQueued(player)

        coVerify(exactly = 0) { storage.hasQueuedKeyGives(any()) }
    }
}
