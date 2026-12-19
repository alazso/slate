package so.alaz.slate.player

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.opening.FakeItemCodec
import so.alaz.slate.opening.InventorySlots
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher

class ClaimServiceTest {
    private lateinit var player: Player
    private lateinit var inventory: PlayerInventory
    private lateinit var slots: InventorySlots
    private val playerId: UUID = UUID.randomUUID()
    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()

    @BeforeEach
    fun setUp() {
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
        mockkStatic(Bukkit::class)
        mockkObject(ItemUtil)
        FakeItemCodec.install()
        player = mockk(relaxed = true)
        inventory = mockk(relaxed = true)
        every { player.uniqueId } returns playerId
        every { player.name } returns "Tester"
        every { player.inventory } returns inventory
        every { Bukkit.getPlayer(playerId) } returns player
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.dispatchCommand(any(), any()) } returns true
        slots = InventorySlots(STORAGE_SLOTS)
        slots.install(inventory)
        every { inventory.maxStackSize } returns 99
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
        unmockkObject(ItemUtil)
        FakeItemCodec.uninstall()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `empty pending returns zero summary`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns emptyList()

        val service = ClaimService(storage, mockk<CrateManager>(relaxed = true), FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(0, 0, 0), summary)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
    }

    @Test
    fun `successful delivery clears pending storage and reports delivered count`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward")
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))

        val service = ClaimService(storage, crateManager, FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 0) { storage.addPendingPrize(playerId, any(), any(), any()) }
    }

    @Test
    fun `a pending prize from an earlier version that owes no item and no command is removed`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", items = emptyList())
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `items that do not fit at all keep the prize pending unchanged`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward")
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        slots.fill()

        val service = ClaimService(storage, crateManager, FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(emptyMap<Material, Int>(), slots.given)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `items that do not fit stay pending while the owed commands run once`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        every { inventory.addItem(*anyVararg()) } returns hashMapOf(0 to oneItem())

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "vault", "reward", PendingParts(items = mapOf(0 to null))) }
        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "give Tester diamond") }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a claim into a partly full inventory gives what fits and a claim with room gives the rest once`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate(
            "vault",
            "reward",
            commands = listOf("give %player% diamond"),
            items = listOf(PrizeItem("DIAMOND", amount = 64), PrizeItem("EMERALD", amount = 64)),
        )
        every { crateManager.byId("vault") } returns crate
        val written = CopyOnWriteArrayList<PendingParts?>(listOf(null))
        coEvery { storage.addPendingPrize(playerId, "vault", "reward", captureNullable(written)) } returns Unit
        coEvery { storage.getPendingPrizes(playerId) } answers {
            listOf(PendingPrize("vault", "reward", java.time.Instant.now(), written.last()))
        }
        every { ItemUtil.expandPrizeItem(match { it.material == "DIAMOND" }, any()) } answers {
            listOf(InventorySlots.stack(Material.DIAMOND, 64))
        }
        every { ItemUtil.expandPrizeItem(match { it.material == "EMERALD" }, any()) } answers {
            listOf(InventorySlots.stack(Material.EMERALD, 64))
        }
        slots.fill(emptySlots = 1)
        slots.put(0, Material.DIAMOND, 60)
        val service = ClaimService(storage, crateManager, FakeDispatcher())

        val first = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), first)
        assertEquals(mapOf(Material.DIAMOND to 64), slots.given)
        assertEquals(PendingParts(items = mapOf(1 to null)), written.last())
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "give Tester diamond") }

        slots.clear()
        val second = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), second)
        assertEquals(mapOf(Material.DIAMOND to 64, Material.EMERALD to 64), slots.given)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), any()) }
        coVerify(exactly = 2) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingPrize(any(), any(), any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a partly delivered claim rewrites only the prizes kept pending`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward")
        every { crateManager.byId("vault") } returns crate
        every { crateManager.byId("missing") } returns null
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            PendingPrize("vault", "reward", java.time.Instant.now()),
            PendingPrize("missing", "p", java.time.Instant.now()),
        )
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))

        val service = ClaimService(storage, crateManager, FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 2, delivered = 1, remaining = 1), summary)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "missing", "p", null) }
        coVerify(exactly = 0) { storage.addPendingPrize(playerId, "vault", "reward", any()) }
    }

    @Test
    fun `a command that does not run stays pending without the items given before it and is reported under claim`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        every { Bukkit.dispatchCommand(any(), any()) } returns false

        val service = ClaimService(storage, crateManager, FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.DIAMOND to 1), slots.given)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "vault", "reward", PendingParts(commands = listOf(0))) }
        assertEquals(listOf("claim"), reported.map { it.first })
        assertEquals("Command delivery failed for 'give %player% diamond'", reported.single().second.message)
    }

    @Test
    fun `a command that throws is dropped and never run again`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", commands = listOf("first %player%", "second %player%"), items = emptyList())
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            PendingPrize("vault", "reward", java.time.Instant.now(), PendingParts(commands = listOf(0, 1))),
        )
        every { Bukkit.dispatchCommand(any(), "first Tester") } throws IllegalStateException("broken command")

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "vault", "reward", PendingParts(commands = listOf(1))) }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "second Tester") }
        assertEquals("broken command", reported.single().second.message)
    }

    @Test
    fun `a refused player thread keeps the prize pending without reporting it`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()

        val service = ClaimService(storage, crateManager, dispatcher)
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `missing crate keeps prize pending without invoking delivery`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("missing") } returns null
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("missing", "p", java.time.Instant.now()))

        val service = ClaimService(storage, crateManager, FakeDispatcher())
        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `close waits for a running claim and refuses later claims`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward")
        every { crateManager.byId("vault") } returns crate
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = ClaimService(storage, crateManager, dispatcher)

        val running = async { service.claimPending(player) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        assertEquals(1, service.close(java.time.Duration.ZERO))

        dispatcher.refuse()

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), running.await())
        assertEquals(0, service.close(java.time.Duration.ZERO))
        assertEquals(ClaimSummary(0, 0, 0), service.claimPending(player))
        coVerify(exactly = 1) { storage.getPendingPrizes(playerId) }
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
    }

    @Test
    fun `a claim cancelled after giving a prize removes it from storage and gives no further prize`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val first = stubCrate("vault", "reward")
        val second = stubCrate("chest", "bonus")
        every { crateManager.byId("vault") } returns first
        every { crateManager.byId("chest") } returns second
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            PendingPrize("vault", "reward", java.time.Instant.now()),
            PendingPrize("chest", "bonus", java.time.Instant.now()),
        )
        coEvery { storage.clearPendingPrizes(playerId) } coAnswers { yield() }
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = ClaimService(storage, crateManager, dispatcher)

        val running = async { service.claimPending(player) }
        testScheduler.runCurrent()
        dispatcher.runHeld()
        running.cancel()
        running.join()

        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "chest", "bonus", null) }
        coVerify(exactly = 0) { storage.addPendingPrize(playerId, "vault", "reward", any()) }
    }

    @Test
    fun `a snapshot gives its stored items and commands without reading the crate`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>()
        val snapshot = PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 70)), commands = listOf("first %player%"))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(pendingSnapshot(snapshot))

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(mapOf(Material.DIAMOND to 70), slots.given)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        io.mockk.verify(exactly = 0) { crateManager.byId(any()) }
        io.mockk.verify(exactly = 0) { ItemUtil.expandPrizeItem(any(), any()) }
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any()) }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a snapshot item that does not fit keeps only its leftover pending while its commands run`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 100)), commands = listOf("first %player%"))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(pendingSnapshot(snapshot))
        slots.fill(emptySlots = 1)

        val summary = ClaimService(storage, mockk(), FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.DIAMOND to 64), slots.given)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) {
            storage.addPendingSnapshot(playerId, "vault", "reward", PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 36))))
        }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `an unbuilt snapshot item that builds at the claim keeps what does not fit as a stored stack`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val emeralds = PrizeItem("EMERALD", amount = 64)
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(pendingSnapshot(PrizeSnapshot(items = listOf(SnapshotItem.Unbuilt(emeralds)))))
        every { ItemUtil.expandPrizeItem(emeralds, "reward") } answers { listOf(InventorySlots.stack(Material.EMERALD, 64)) }
        slots.fill()
        slots.put(0, Material.EMERALD, 54)

        val summary = ClaimService(storage, mockk(), FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.EMERALD to 10), slots.given)
        coVerify(exactly = 1) {
            storage.addPendingSnapshot(playerId, "vault", "reward", PrizeSnapshot(items = listOf(stored(Material.EMERALD, 54))))
        }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a snapshot item that cannot be built or decoded stays pending unchanged and is reported`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(
            items = listOf(SnapshotItem.Unbuilt(PrizeItem("DIAMOND"), 2), SnapshotItem.Stack("not a stack", 1)),
        )
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(pendingSnapshot(snapshot))
        every { ItemUtil.expandPrizeItem(any(), any()) } throws IllegalStateException("Invalid prize item 'DIAMOND' in prize 'reward'")

        val summary = ClaimService(storage, mockk(), FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(emptyMap<Material, Int>(), slots.given)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        coVerify(exactly = 0) { storage.addPendingSnapshot(any(), any(), any(), any()) }
        assertEquals(
            listOf("Invalid prize item 'DIAMOND' in prize 'reward'", "A stored item of prize 'reward' could not be decoded"),
            reported.map { it.second.message },
        )
    }

    @Test
    fun `a claim rewrites a snapshot kept pending as a snapshot and an older pending prize as it was`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("missing") } returns null
        val kept = PrizeSnapshot(commands = listOf("first %player%"))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 1)))),
            PendingPrize("vault", "kept", java.time.Instant.now(), snapshot = kept),
            PendingPrize("missing", "p", java.time.Instant.now(), PendingParts(commands = listOf(1))),
        )
        every { Bukkit.dispatchCommand(any(), "first Tester") } returns false

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 3, delivered = 1, remaining = 2), summary)
        coVerify(exactly = 1) { storage.clearPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.addPendingSnapshot(playerId, "vault", "kept", kept) }
        coVerify(exactly = 1) { storage.addPendingPrize(playerId, "missing", "p", PendingParts(commands = listOf(1))) }
        coVerify(exactly = 0) { storage.addPendingSnapshot(playerId, "vault", "reward", any()) }
    }

    @Test
    fun `an older pending prize whose prize was removed stays pending and is logged as a warning`() = runTest {
        val warnings = CopyOnWriteArrayList<String>()
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : java.util.logging.Handler() {
                override fun publish(record: java.util.logging.LogRecord) {
                    if (record.level == java.util.logging.Level.WARNING) warnings += record.message
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports())
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "other")
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(PendingPrize("vault", "reward", java.time.Instant.now()))

        val summary = ClaimService(storage, crateManager, FakeDispatcher()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 0) { storage.clearPendingPrizes(any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("Pending prize 'reward' of crate 'vault' of Tester"), warnings.single())
    }

    /** A pending prize of prize `reward` of crate `vault` that gives [snapshot]. */
    private fun pendingSnapshot(snapshot: PrizeSnapshot) =
        PendingPrize("vault", "reward", java.time.Instant.now(), snapshot = snapshot)

    /** [amount] stored units of [material]. */
    private fun stored(material: Material, amount: Int) = SnapshotItem.Stack(FakeItemCodec.encoded(material), amount)

    /** A stack of 1 diamond. */
    private fun oneItem(): ItemStack = InventorySlots.stack(Material.DIAMOND, 1)

    private fun stubCrate(
        crateId: String,
        prizeId: String,
        commands: List<String> = emptyList(),
        items: List<PrizeItem> = listOf(PrizeItem(material = "DIAMOND")),
    ): CrateDefinition = CrateDefinition(
        id = crateId,
        name = crateId,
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
        prizes = listOf(
            Prize(
                id = prizeId,
                name = "Reward",
                tier = null,
                weight = 1,
                chance = null,
                broadcast = false,
                broadcastMessage = "",
                items = items,
                commands = commands,
                messages = emptyList(),
            ),
        ),
    )

    private companion object {
        const val STORAGE_SLOTS = 36
    }
}
