package so.alaz.slate.key

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports

class AuditedKeyServiceTest {
    private val playerId = UUID.randomUUID()
    private val player = mockk<Player> {
        every { uniqueId } returns playerId
        every { name } returns "Steve"
    }
    private val crate = mockk<CrateDefinition> { every { id } returns "alpha" }
    private val keys = mockk<KeyService>(relaxed = true)
    private val storage = mockk<StorageService>(relaxed = true)
    private val audited = AuditedKeyService(keys, storage, "server-a")

    @BeforeEach
    fun quietLog() {
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, ErrorReports())
    }

    @AfterEach
    fun restoreLog() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
    }

    private fun record(keyType: KeyType, amount: Int, name: String?) =
        KeyGiveRecord(playerId, name, "alpha", keyType, amount, KeyGiveSource.API, serverId = "server-a")

    @Test
    fun `a virtual give of another plugin credits and records the keys in one write`() = runTest {
        audited.giveVirtualKeys(playerId, "alpha", 4)

        coVerify(exactly = 1) { storage.recordKeyGive(record(KeyType.Virtual, 4, null).copy(virtual = 4)) }
        coVerify(exactly = 0) { keys.giveVirtualKeys(any(), any(), any(), any()) }
    }

    @Test
    fun `a physical give of another plugin is recorded with where its keys went, and a record failure keeps the keys`() = runTest {
        coEvery { keys.givePhysicalKeys(player, crate, 5) } returns 3
        coEvery { keys.deliverPhysicalKeys(player, crate, 2, InventoryFull.VIRTUAL) } returns PhysicalKeyDelivery(1, 0, 1)
        coEvery { storage.recordKeyGive(match { it.amount == 1 }) } throws IllegalStateException("database down")

        assertEquals(3, audited.givePhysicalKeys(player, crate, 5))
        assertEquals(PhysicalKeyDelivery(1, 0, 1), audited.deliverPhysicalKeys(player, crate, 2, InventoryFull.VIRTUAL))

        coVerify(exactly = 1) { storage.recordKeyGive(record(KeyType.Physical, 3, "Steve").copy(placed = 3)) }
        coVerify(exactly = 1) { storage.recordKeyGive(record(KeyType.Physical, 1, "Steve").copy(placed = 1)) }
    }

    @Test
    fun `the other calls are those of the key service`() = runTest {
        coEvery { keys.getVirtualKeys(playerId, "alpha") } returns 7

        assertEquals(7, audited.getVirtualKeys(playerId, "alpha"))
        audited.takeVirtualKeys(playerId, "alpha", 2)

        coVerify(exactly = 1) { keys.takeVirtualKeys(playerId, "alpha", 2) }
        coVerify(exactly = 0) { storage.recordKeyGive(any()) }
    }
}
