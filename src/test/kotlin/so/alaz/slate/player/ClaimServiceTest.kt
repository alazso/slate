package so.alaz.slate.player

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.ItemMeta
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.FakeItemCodec
import so.alaz.slate.opening.InventorySlots
import so.alaz.slate.opening.RewardWinner
import so.alaz.slate.opening.SnapshotStacks
import so.alaz.slate.storage.ClaimPart
import so.alaz.slate.storage.ClosedOperation
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.PendingPrizeTakenException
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
    private val sent = CopyOnWriteArrayList<String>()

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

        val summary = claims(storage, mockk<CrateManager>(relaxed = true)).claimPending(player)

        assertEquals(ClaimSummary(0, 0, 0), summary)
        coVerify(exactly = 0) { storage.takePendingPrizes(any(), any(), any(), any()) }
        coVerify(exactly = 0) { storage.settleClaim(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a pending prize is taken from storage before it is given and nothing is stored again once it is given`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward")
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("vault", "reward", id = 1))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        coVerifyOrder {
            storage.takePendingPrizes(playerId, listOf(1L), any(), any())
            inventory.addItem(*anyVararg())
            storage.settleClaim(playerId, any(), any(), emptyList(), emptyList())
        }
        coVerify(exactly = 0) { storage.addPendingPrize(any(), any(), any(), any()) }
    }

    @Test
    fun `a pending prize from an earlier version that owes no item and no command is removed`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward", items = emptyList())
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("vault", "reward", id = 1))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L), any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), emptyList()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `items that do not fit at all keep the prize pending unchanged`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward")
        val entry = legacy("vault", "reward", id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        slots.fill()

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(emptyMap<Material, Int>(), slots.given)
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(entry), emptyList()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `items that do not fit stay pending while the owed commands run once`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        val entry = legacy("vault", "reward", id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        every { inventory.addItem(*anyVararg()) } returns hashMapOf(0 to oneItem())

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 1) {
            storage.settleClaim(playerId, any(), any(), listOf(entry.copy(remaining = PendingParts(items = mapOf(0 to null)))), emptyList())
        }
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
        coEvery { storage.settleClaim(playerId, any(), any(), any(), any()) } answers {
            arg<List<PendingPrize>>(3).forEach { written += it.remaining }
        }
        coEvery { storage.getPendingPrizes(playerId) } answers {
            listOf(PendingPrize("vault", "reward", AT, written.last(), id = written.size.toLong()))
        }
        every { ItemUtil.expandPrizeItem(match { it.material == "DIAMOND" }, any()) } answers {
            listOf(InventorySlots.stack(Material.DIAMOND, 64))
        }
        every { ItemUtil.expandPrizeItem(match { it.material == "EMERALD" }, any()) } answers {
            listOf(InventorySlots.stack(Material.EMERALD, 64))
        }
        slots.fill(emptySlots = 1)
        slots.put(0, Material.DIAMOND, 60)
        val service = claims(storage, crateManager)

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
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L), any(), any()) }
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(2L), any(), any()) }
        assertEquals(2, written.size)
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a pending prize that cannot be resolved is neither taken nor stored again`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward")
        every { crateManager.byId("missing") } returns null
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            legacy("vault", "reward", id = 1),
            legacy("missing", "p", id = 2),
        )
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 2, delivered = 1, remaining = 1), summary)
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L), any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), emptyList()) }
    }

    @Test
    fun `a command that does not run stays pending without the items given before it and is reported under claim`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        val entry = legacy("vault", "reward", id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        every { Bukkit.dispatchCommand(any(), any()) } returns false

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.DIAMOND to 1), slots.given)
        coVerify(exactly = 1) {
            storage.settleClaim(playerId, any(), any(), listOf(entry.copy(remaining = PendingParts(commands = listOf(0)))), emptyList())
        }
        assertEquals(listOf("claim"), reported.map { it.first })
        assertEquals("Command delivery failed for 'give %player% diamond'", reported.single().second.message)
    }

    @Test
    fun `a command that throws is dropped and never run again`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crate = stubCrate("vault", "reward", commands = listOf("first %player%", "second %player%"), items = emptyList())
        every { crateManager.byId("vault") } returns crate
        val entry = legacy("vault", "reward", PendingParts(commands = listOf(0, 1)), id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { Bukkit.dispatchCommand(any(), "first Tester") } throws IllegalStateException("broken command")

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 1) {
            storage.settleClaim(
                playerId,
                any(),
                any(),
                listOf(entry.copy(remaining = PendingParts(commands = listOf(1)), outcomeUnknown = true)),
                emptyList(),
            )
        }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "second Tester") }
        assertEquals("broken command", reported.single().second.message)
    }

    @Test
    fun `a refused player thread keeps the prize pending without reporting it`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        val entry = legacy("vault", "reward", id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()

        val summary = claims(storage, crateManager, dispatcher).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(entry), emptyList()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `missing crate keeps prize pending without invoking delivery`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("missing") } returns null
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("missing", "p", id = 1))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 0) { storage.takePendingPrizes(any(), any(), any(), any()) }
        coVerify(exactly = 0) { storage.settleClaim(any(), any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
    }

    @Test
    fun `close waits for a running claim and refuses later claims`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward")
        val entry = legacy("vault", "reward", id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = claims(storage, crateManager, dispatcher)

        val running = async { service.claimPending(player) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())
        assertEquals(1, service.close(java.time.Duration.ZERO))

        dispatcher.refuse()

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), running.await())
        assertEquals(0, service.close(java.time.Duration.ZERO))
        assertEquals(ClaimSummary(0, 0, 0), service.claimPending(player))
        coVerify(exactly = 1) { storage.getPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(entry), emptyList()) }
    }

    @Test
    fun `a claim cancelled after giving a prize stores again only the prize it did not give`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward")
        every { crateManager.byId("chest") } returns stubCrate("chest", "bonus")
        val bonus = legacy("chest", "bonus", id = 2)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("vault", "reward", id = 1), bonus)
        coEvery { storage.settleClaim(playerId, any(), any(), any(), any()) } coAnswers { yield() }
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(mockk<ItemStack>(relaxed = true))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = claims(storage, crateManager, dispatcher)

        val running = async { service.claimPending(player) }
        testScheduler.runCurrent()
        dispatcher.runHeld()
        running.cancel()
        running.join()

        io.mockk.verify(exactly = 1) { inventory.addItem(*anyVararg()) }
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L, 2L), any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(bonus), emptyList()) }
    }

    @Test
    fun `a snapshot gives its stored items, messages and commands without reading the crate`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>()
        val snapshot = PrizeSnapshot(
            items = listOf(stored(Material.DIAMOND, 70)),
            commands = listOf("first %player%"),
            messages = listOf("<green>You won"),
        )
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(pendingSnapshot(snapshot))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(mapOf(Material.DIAMOND to 70), slots.given)
        assertEquals(listOf("<green>You won"), sent.toList())
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        io.mockk.verify(exactly = 0) { crateManager.byId(any()) }
        io.mockk.verify(exactly = 0) { ItemUtil.expandPrizeItem(any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), emptyList()) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a snapshot item that does not fit keeps only its leftover pending while its messages and commands go out`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(
            items = listOf(stored(Material.DIAMOND, 100)),
            commands = listOf("first %player%"),
            messages = listOf("<green>You won"),
        )
        val entry = pendingSnapshot(snapshot)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        slots.fill(emptySlots = 1)

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.DIAMOND to 64), slots.given)
        assertEquals(listOf("<green>You won"), sent.toList())
        coVerify(exactly = 1) {
            storage.settleClaim(
                playerId,
                any(),
                any(),
                listOf(entry.copy(snapshot = PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 36))))),
                emptyList(),
            )
        }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `an unbuilt snapshot item that builds at the claim keeps what does not fit as a stored stack`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val emeralds = PrizeItem("EMERALD", amount = 64)
        val entry = pendingSnapshot(PrizeSnapshot(items = listOf(SnapshotItem.Unbuilt(emeralds))))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(emeralds, "reward") } answers { listOf(InventorySlots.stack(Material.EMERALD, 64)) }
        slots.fill()
        slots.put(0, Material.EMERALD, 54)

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(mapOf(Material.EMERALD to 10), slots.given)
        coVerify(exactly = 1) {
            storage.settleClaim(
                playerId,
                any(),
                any(),
                listOf(entry.copy(snapshot = PrizeSnapshot(items = listOf(stored(Material.EMERALD, 54, filled = true))))),
                emptyList(),
            )
        }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
    }

    @Test
    fun `a stored stack whose placeholders were filled in is given and kept pending as stored, without a second fill`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val messages = placeholderApi(mapOf("%player_ip%" to "127.0.0.1"))
        val meta = loreMeta("Typed %player_ip% in chat", "Signed <player_uuid>")
        every { SnapshotStacks.decode(FILLED_LORE) } answers { loreStack(Material.DIAMOND, 1, meta) }
        val leftover = SnapshotItem.Stack(FILLED_LORE, 100, filled = true)
        val entry = pendingSnapshot(PrizeSnapshot(items = listOf(leftover)))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        slots.fill(emptySlots = 1)

        try {
            val summary = claims(storage, mockk()).claimPending(player)

            assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
            assertEquals(mapOf(Material.DIAMOND to 64), slots.given)
            io.mockk.verify(exactly = 0) { meta.lore(any()) }
            io.mockk.verify(exactly = 0) { meta.displayName(any()) }
            io.mockk.verify(exactly = 0) { messages.placeholder(any(), any()) }
            coVerify(exactly = 1) {
                storage.settleClaim(
                    playerId,
                    any(),
                    any(),
                    listOf(entry.copy(snapshot = PrizeSnapshot(items = listOf(leftover.copy(amount = 36))))),
                    emptyList(),
                )
            }
            assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a stored stack whose placeholders were not filled in is filled in at the claim`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        placeholderApi(mapOf("%vault_rank%" to "VIP"))
        val meta = loreMeta("Won by <player>", "Rank %vault_rank%")
        val lore = mutableListOf<List<Component>>()
        every { meta.lore(capture(lore)) } returns Unit
        every { SnapshotStacks.decode(FILLED_LORE) } answers { loreStack(Material.DIAMOND, 1, meta) }
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(pendingSnapshot(PrizeSnapshot(items = listOf(SnapshotItem.Stack(FILLED_LORE, 1)))))

        try {
            val summary = claims(storage, mockk()).claimPending(player)

            assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
            assertEquals(
                listOf(listOf("Won by Tester", "Rank VIP")),
                lore.map { lines -> lines.map(PlainTextComponentSerializer.plainText()::serialize) },
            )
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a snapshot item that cannot be built or decoded stays pending unchanged and is reported`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(
            items = listOf(SnapshotItem.Unbuilt(PrizeItem("DIAMOND"), 2), SnapshotItem.Stack("not a stack", 1)),
        )
        val entry = pendingSnapshot(snapshot)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        every { ItemUtil.expandPrizeItem(any(), any()) } throws IllegalStateException("Invalid prize item 'DIAMOND' in prize 'reward'")

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(emptyMap<Material, Int>(), slots.given)
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(entry), emptyList()) }
        assertEquals(
            listOf("Invalid prize item 'DIAMOND' in prize 'reward'", "A stored item of prize 'reward' could not be decoded"),
            reported.map { it.second.message },
        )
    }

    @Test
    fun `a claim stores again a snapshot kept pending as a snapshot and leaves an unresolved older pending prize`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("missing") } returns null
        val kept = PendingPrize("vault", "kept", AT, snapshot = PrizeSnapshot(commands = listOf("first %player%")), id = 2)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 1))), id = 1),
            kept,
            legacy("missing", "p", PendingParts(commands = listOf(1)), id = 3),
        )
        every { Bukkit.dispatchCommand(any(), "first Tester") } returns false

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 3, delivered = 1, remaining = 2), summary)
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L, 2L), any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(kept), emptyList()) }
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
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("vault", "reward", id = 1))

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        coVerify(exactly = 0) { storage.takePendingPrizes(any(), any(), any(), any()) }
        io.mockk.verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        assertEquals(1, warnings.size)
        assertTrue(warnings.single().contains("Pending prize 'reward' of crate 'vault' of Tester"), warnings.single())
    }

    @Test
    fun `a claim while the same player's claim runs is in progress and takes nothing`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = claims(storage, mockk(), dispatcher)

        val running = async { service.claimPending(player) }
        testScheduler.runCurrent()
        assertEquals(1, dispatcher.held())

        assertEquals(ClaimSummary(0, 0, 0, inProgress = true), service.claimPending(player))

        dispatcher.runHeld()
        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), running.await())
        coVerify(exactly = 1) { storage.getPendingPrizes(playerId) }
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(1L), any(), any()) }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
    }

    @Test
    fun `claims of different players run at the same time`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val otherId = UUID.randomUUID()
        val other = mockk<Player>(relaxed = true)
        every { other.uniqueId } returns otherId
        every { other.name } returns "Other"
        every { Bukkit.getPlayer(otherId) } returns other
        coEvery { storage.getPendingPrizes(any()) } returns
            listOf(pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1))
        val dispatcher = FakeDispatcher()
        dispatcher.hold()
        val service = claims(storage, mockk(), dispatcher)

        val first = async { service.claimPending(player) }
        val second = async { service.claimPending(other) }
        testScheduler.runCurrent()

        assertEquals(2, dispatcher.held())
        dispatcher.runHeld()
        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), first.await())
        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), second.await())
    }

    @Test
    fun `a claim whose pending prize another claim took gives nothing and is in progress`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns
            listOf(pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1))
        coEvery { storage.takePendingPrizes(playerId, any(), any(), any()) } throws PendingPrizeTakenException(1)

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(0, 0, 0, inProgress = true), summary)
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        coVerify(exactly = 0) { storage.settleClaim(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a claim whose pending prizes cannot be taken gives nothing, fails and logs each row with what it owes`() = runTest {
        val errors = CopyOnWriteArrayList<String>()
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        LogUtil.init(
            Logger.getAnonymousLogger().apply {
                useParentHandlers = false
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) {
                        if (record.level == java.util.logging.Level.SEVERE) errors += record.message
                    }

                    override fun flush() = Unit

                    override fun close() = Unit
                })
            },
            reports,
        )
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1),
            pendingSnapshot(PrizeSnapshot(commands = listOf("second %player%")), id = 2),
        )
        coEvery { storage.takePendingPrizes(playerId, any(), any(), any()) } throws IllegalStateException("connection lost")

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 2, delivered = 0, remaining = 2, failed = true), summary)
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        coVerify(exactly = 0) { storage.settleClaim(any(), any(), any(), any(), any()) }
        assertEquals(listOf("connection lost"), reported.map { it.second.message })
        val logged = errors.single()
        assertTrue(
            listOf("Tester", "row 1, prize 'reward'", "first %player%", "row 2, prize 'reward'", "second %player%")
                .all { it in logged },
            logged,
        )
    }

    @Test
    fun `a claim closes the receipt of a prize given in full and keeps the receipt of a prize given in part`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val partial = pendingSnapshot(PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 100))), id = 2)
            .copy(prizeId = "partial", operationId = "op-partial")
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1).copy(operationId = "op-full"),
            partial,
        )
        slots.fill(emptySlots = 1)

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 2, delivered = 1, remaining = 1), summary)
        io.mockk.coVerifyOrder {
            storage.startPendingClaim(playerId, any(), match { it.id == 1L }, ClaimPart.COMMAND)
            storage.settleClaim(playerId, any(), listOf(1L), emptyList(), listOf(ClosedOperation("op-full")))
            storage.startPendingClaim(playerId, any(), match { it.id == 2L }, ClaimPart.ITEMS)
            storage.settleClaim(
                playerId,
                any(),
                listOf(2L),
                listOf(partial.copy(snapshot = PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 36))))),
                emptyList(),
            )
        }
    }

    @Test
    fun `a claim records the start of each part with what the pending prize still owes before it`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(
            items = listOf(stored(Material.DIAMOND, 5)),
            commands = listOf("first %player%", "second %player%"),
            messages = listOf("<green>You won"),
        )
        val entry = pendingSnapshot(snapshot, id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        coVerifyOrder {
            storage.startPendingClaim(playerId, any(), entry, ClaimPart.ITEMS)
            inventory.addItem(*anyVararg())
            storage.startPendingClaim(playerId, any(), entry.copy(snapshot = snapshot.copy(items = emptyList())), ClaimPart.MESSAGES)
            storage.startPendingClaim(
                playerId,
                any(),
                entry.copy(snapshot = PrizeSnapshot(commands = listOf("first %player%", "second %player%"))),
                ClaimPart.COMMAND,
            )
            Bukkit.dispatchCommand(any(), "first Tester")
            storage.startPendingClaim(playerId, any(), entry.copy(snapshot = PrizeSnapshot(commands = listOf("second %player%"))), ClaimPart.COMMAND)
            Bukkit.dispatchCommand(any(), "second Tester")
            storage.settleClaim(playerId, any(), listOf(1L), emptyList(), emptyList())
        }
    }

    @Test
    fun `a part whose start is not stored is not given and the rest of the pending prize is stored again`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val entry = pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%", "second %player%")), id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        val second = entry.copy(snapshot = PrizeSnapshot(commands = listOf("second %player%")))
        coEvery { storage.startPendingClaim(playerId, any(), second, ClaimPart.COMMAND) } throws IllegalStateException("database gone")

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        io.mockk.verify(exactly = 0) { Bukkit.dispatchCommand(any(), "second Tester") }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), listOf(1L), listOf(second), emptyList()) }
    }

    @Test
    fun `a pending prize whose outcome cannot be stored is logged and the next pending prize is still given`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val first = pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%")), id = 1)
        val second = pendingSnapshot(PrizeSnapshot(commands = listOf("second %player%")), id = 2)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(first, second)
        coEvery { storage.settleClaim(playerId, any(), listOf(1L), any(), any()) } throws IllegalStateException("database gone")

        val summary = claims(storage, mockk()).claimPending(player)

        assertEquals(ClaimSummary(total = 2, delivered = 2, remaining = 0), summary)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "second Tester") }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), listOf(2L), emptyList(), emptyList()) }
        assertEquals(listOf("claim"), reported.map { it.first })
    }

    @Test
    fun `a stored broadcast is sent once between the messages and the commands, for the winner's UUID and crate`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val snapshot = PrizeSnapshot(
            commands = listOf("eco give %player_uuid% 5 %crate%"),
            messages = listOf("<green>You won"),
            broadcast = "<gold>%player%</gold> won",
        )
        val entry = pendingSnapshot(snapshot, id = 1)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(entry)
        val broadcasts = CopyOnWriteArrayList<Pair<String, RewardWinner>>()
        val service = ClaimService(
            storage,
            mockk(),
            FakeDispatcher(),
            sendBroadcast = { _, broadcast, winner -> broadcasts += broadcast to winner },
        ) { _, message, _ -> sent += message }

        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(listOf("<gold>%player%</gold> won" to RewardWinner(playerId, "Tester", "vault")), broadcasts.toList())
        coVerifyOrder {
            storage.startPendingClaim(playerId, any(), entry, ClaimPart.MESSAGES)
            storage.startPendingClaim(playerId, any(), entry.copy(snapshot = snapshot.copy(messages = emptyList())), ClaimPart.BROADCAST)
            storage.startPendingClaim(playerId, any(), entry.copy(snapshot = PrizeSnapshot(commands = snapshot.commands)), ClaimPart.COMMAND)
            Bukkit.dispatchCommand(any(), "eco give $playerId 5 vault")
        }
    }

    @Test
    fun `a broadcast that throws is not sent again and the receipt closes with an unknown outcome`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%"), broadcast = "<gold>won"), id = 1)
                .copy(operationId = "op"),
        )
        var tries = 0
        val service = ClaimService(
            storage,
            mockk(),
            FakeDispatcher(),
            sendBroadcast = { _, _, _ ->
                tries++
                throw IllegalStateException("chat broke")
            },
        ) { _, message, _ -> sent += message }

        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        assertEquals(1, tries)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), listOf(ClosedOperation("op", unknown = true))) }
        assertEquals(listOf("chat broke"), reported.map { it.second.message })
    }

    @Test
    fun `messages that throw are not sent again and the receipt closes with an unknown outcome`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            pendingSnapshot(PrizeSnapshot(commands = listOf("first %player%"), messages = listOf("<green>You won")), id = 1)
                .copy(operationId = "op"),
        )
        val service = ClaimService(storage, mockk(), FakeDispatcher()) { _, _, _ -> throw IllegalStateException("chat broke") }

        val summary = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), summary)
        io.mockk.verify(exactly = 1) { Bukkit.dispatchCommand(any(), "first Tester") }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), listOf(ClosedOperation("op", unknown = true))) }
        assertEquals(listOf("chat broke"), reported.map { it.second.message })
    }

    @Test
    fun `an unknown outcome of a claim that gave part of a prize closes the receipt when a later claim gives the rest`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val entry = pendingSnapshot(
            PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 1)), messages = listOf("<green>You won")),
            id = 1,
        ).copy(operationId = "op")
        val kept = mutableListOf<PendingPrize>()
        coEvery { storage.settleClaim(playerId, any(), any(), any(), any()) } answers { kept += arg<List<PendingPrize>>(3) }
        coEvery { storage.getPendingPrizes(playerId) } answers { listOf(kept.lastOrNull()?.copy(id = 2) ?: entry) }
        slots.fill(emptySlots = 0)
        val service = ClaimService(storage, mockk(), FakeDispatcher()) { _, _, _ -> throw IllegalStateException("chat broke") }

        val first = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), first)
        val left = entry.copy(snapshot = PrizeSnapshot(items = listOf(stored(Material.DIAMOND, 1))), outcomeUnknown = true)
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), listOf(left), emptyList()) }

        slots.clear()
        val second = service.claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), second)
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), listOf(ClosedOperation("op", unknown = true))) }
    }

    @Test
    fun `a pending prize that cannot be stored again is logged with what it owes`() = runTest {
        val storage = mockk<StorageService>(relaxed = true)
        val crateManager = mockk<CrateManager>(relaxed = true)
        every { crateManager.byId("vault") } returns stubCrate("vault", "reward", commands = listOf("give %player% diamond"))
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(legacy("vault", "reward", id = 1))
        every { ItemUtil.expandPrizeItem(any(), any()) } returns listOf(oneItem())
        slots.fill()
        coEvery { storage.settleClaim(playerId, any(), any(), any(), any()) } throws IllegalStateException("database gone")

        val summary = claims(storage, crateManager).claimPending(player)

        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
        assertEquals(listOf("database gone"), reported.map { it.second.message })
    }

    private fun claims(
        storage: StorageService,
        crateManager: CrateManager,
        dispatcher: FakeDispatcher = FakeDispatcher(),
    ) = ClaimService(storage, crateManager, dispatcher) { _, message, _ -> sent += message }

    /** A pending prize of prize [prizeId] of crate [crateId], written before snapshots, stored as row [id]. */
    private fun legacy(crateId: String, prizeId: String, remaining: PendingParts? = null, id: Long) =
        PendingPrize(crateId, prizeId, AT, remaining, id = id)

    /** A pending prize of prize `reward` of crate `vault` that gives [snapshot], stored as row [id]. */
    private fun pendingSnapshot(snapshot: PrizeSnapshot, id: Long = 1) =
        PendingPrize("vault", "reward", AT, snapshot = snapshot, id = id)

    /** [amount] stored units of [material], whose placeholders were filled in before it was stored when [filled]. */
    private fun stored(material: Material, amount: Int, filled: Boolean = false) =
        SnapshotItem.Stack(FakeItemCodec.encoded(material), amount, filled)

    /** Makes Slate's PlaceholderAPI lookup give [values] for their placeholders and every other one unchanged. */
    private fun placeholderApi(values: Map<String, String>): SlateMessages {
        val messages = mockk<SlateMessages>()
        every { messages.placeholder(any(), any()) } answers { firstArg<String>().let { values[it] ?: it } }
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        return messages
    }

    /** Item meta with no name and [lines] as its lore. */
    private fun loreMeta(vararg lines: String): ItemMeta {
        val meta = mockk<ItemMeta>(relaxed = true)
        every { meta.displayName() } returns null
        every { meta.hasItemName() } returns false
        every { meta.lore() } returns lines.map { Component.text(it) }
        return meta
    }

    /** A stack as [InventorySlots.stack] makes it, holding [meta], whose clones hold the same [meta]. */
    private fun loreStack(material: Material, amount: Int, meta: ItemMeta): ItemStack {
        var current = amount
        val stack = mockk<ItemStack>(relaxed = true)
        every { stack.type } returns material
        every { stack.amount } answers { current }
        every { stack.amount = any() } answers { current = firstArg() }
        every { stack.maxStackSize } returns 64
        every { stack.isSimilar(any()) } answers { firstArg<ItemStack?>()?.type == material }
        every { stack.hasItemMeta() } returns true
        every { stack.itemMeta } returns meta
        every { stack.clone() } answers { loreStack(material, current, meta) }
        return stack
    }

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
        const val FILLED_LORE = "lore:DIAMOND"
        val AT: Instant = Instant.parse("2026-12-01T00:00:00Z")
    }
}
