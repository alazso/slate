package so.alaz.slate.storage

import com.mojang.brigadier.CommandDispatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.nio.file.Path
import java.math.BigDecimal
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.ClaimSummary
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.Storage
import so.alaz.taffy.storage.TxWork
import so.alaz.taffy.storage.StorageSettings
import so.alaz.taffy.test.RaceRunner

/** The [TaffyStorage] suite, run by a subclass on the database its [databases] make, one new database per test. */
@Tag("database")
abstract class StorageServiceSuite {
    @TempDir
    lateinit var dataPath: Path

    private lateinit var database: TestDatabase

    protected abstract fun databases(): TestDatabaseSource

    @BeforeEach
    fun createDatabase() {
        database = databases().create(dataPath)
    }

    @Test
    fun `a fresh start creates every table`() = runTest {
        withStorage { }

        assertTrue(database.tables().containsAll(SLATE_TABLES)) { database.tables().toString() }
    }

    @Test
    fun `storage persists state across restart`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val openAt = Instant.parse("2026-01-01T00:00:00Z")

        withStorage { storage ->
            storage.setVirtualKeys(playerId, crateId, 9)
            storage.setPityCount(playerId, crateId, 3)
            storage.setCooldown(playerId, crateId, openAt)
            storage.addPendingPrize(playerId, crateId, "diamond_pack", null)
            storage.logOpen(playerId, crateId, "diamond_pack", "Diamond Pack", KeyType.Virtual)
            storage.upsertCrateAnchor(crateId = crateId, worldKey = "minecraft:world", x = 10, y = 64, z = 10)
        }

        withStorage { storage ->
            assertEquals(9, storage.getVirtualKeys(playerId, crateId))
            assertEquals(3, storage.getPityCount(playerId, crateId))
            assertEquals(openAt, storage.getCooldown(playerId, crateId))
            assertEquals(1, storage.countOpens(playerId, crateId))
            val pending = storage.getPendingPrizes(playerId)
            assertEquals(1, pending.size)
            assertEquals("diamond_pack", pending.single().prizeId)
            val anchor = storage.getCrateAnchor(worldKey = "minecraft:world", x = 10, y = 64, z = 10)
            assertNotNull(anchor)
            assertEquals(crateId, anchor!!.crateId)
        }
    }

    @Test
    fun `pending prizes are read oldest first`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addPendingPrize(playerId, "rare", "prize_a", null)
            storage.addPendingPrize(playerId, "rare", "prize_b", null)
            assertEquals(listOf("prize_a", "prize_b"), storage.getPendingPrizes(playerId).map { it.prizeId })
            assertTrue(storage.getPendingPrizes(UUID.randomUUID()).isEmpty())
        }
    }

    @Test
    fun `a pending prize keeps the parts it still owes`() = runTest {
        val playerId = UUID.randomUUID()
        val leftovers = PendingParts(items = mapOf(1 to 34, 3 to null), commands = listOf(2, 0))
        withStorage { storage ->
            storage.addPendingPrize(playerId, "rare", "prize_a", leftovers)
            storage.addPendingPrize(playerId, "rare", "prize_b", PendingParts(commands = listOf(1)))
            storage.addPendingPrize(playerId, "rare", "prize_c", null)
        }

        withStorage { storage ->
            assertEquals(
                listOf(leftovers, PendingParts(commands = listOf(1)), null),
                storage.getPendingPrizes(playerId).map { it.remaining },
            )
        }
    }

    @Test
    fun `a pending prize keeps the snapshot of what it gives next to older pending prizes`() = runTest {
        val playerId = UUID.randomUUID()
        // Past the 64 KiB a MySQL or MariaDB TEXT column holds.
        val large = "A".repeat(70_000)
        val snapshot = PrizeSnapshot(
            items = listOf(
                SnapshotItem.Stack(large, 37),
                SnapshotItem.Unbuilt(
                    PrizeItem(
                        material = "DIAMOND_SWORD",
                        amount = 2,
                        customItem = CustomItemReference.parse("nexo:ruby"),
                        customModelData = listOf(1.5f),
                        pdc = mapOf("slate:tag" to "won"),
                    ),
                    amount = 1,
                ),
                SnapshotItem.Unbuilt(PrizeItem(material = "STONE", serialized = "c3RvbmU=")),
            ),
            commands = listOf("give %player% diamond 1", "say \"done\""),
        )
        withStorage { storage ->
            storage.addPendingPrize(playerId, "rare", "prize_a", PendingParts(commands = listOf(1)))
            storage.addPendingSnapshot(playerId, "rare", "prize_b", snapshot, null)
            storage.addPendingSnapshot(playerId, "rare", "prize_c", PrizeSnapshot(commands = listOf("say hi")), null)
        }

        withStorage { storage ->
            val pending = storage.getPendingPrizes(playerId)
            assertEquals(listOf("prize_a", "prize_b", "prize_c"), pending.map { it.prizeId })
            assertEquals(listOf(PendingParts(commands = listOf(1)), null, null), pending.map { it.remaining })
            assertEquals(listOf(null, snapshot, PrizeSnapshot(commands = listOf("say hi"))), pending.map { it.snapshot })
        }
    }

    @Test
    fun `a take removes each named pending prize once and removes nothing when one is gone`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            for (prizeId in listOf("a", "b", "c")) {
                storage.addPendingSnapshot(playerId, "rare", prizeId, PrizeSnapshot(commands = listOf("say $prizeId")), null)
            }
            val (a, b, c) = storage.getPendingPrizes(playerId)

            storage.takePendingPrizes(playerId, listOf(a.id))
            val gone = runCatching { storage.takePendingPrizes(playerId, listOf(b.id, a.id)) }.exceptionOrNull()
            val otherPlayer = runCatching { storage.takePendingPrizes(UUID.randomUUID(), listOf(c.id)) }.exceptionOrNull()

            assertTrue(gone is PendingPrizeTakenException) { gone?.stackTraceToString().orEmpty() }
            assertEquals(a.id, (gone as PendingPrizeTakenException).id)
            assertTrue(otherPlayer is PendingPrizeTakenException) { otherPlayer?.stackTraceToString().orEmpty() }
            assertEquals(listOf(b.id, c.id), storage.getPendingPrizes(playerId).map { it.id })
        }
    }

    @Test
    fun `settling a claim stores the kept prizes as they were and closes the receipts of the prizes given`() = runTest {
        val playerId = UUID.randomUUID()
        val wonAt = Instant.parse("2026-03-04T05:06:07Z")
        val pendingSteps = listOf(
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 1: DIAMOND x64"),
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 1: DIAMOND x36"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "say a"),
        )
        val kept = PendingPrize(
            "rare",
            "b",
            wonAt,
            snapshot = PrizeSnapshot(commands = listOf("say b"), messages = listOf("<green>You won")),
            operationId = "op-kept",
            outcomeUnknown = true,
            id = 41,
        )
        val keptOlder = PendingPrize("rare", "c", wonAt, remaining = PendingParts(commands = listOf(1)), id = 42)
        val failedSteps = pendingSteps + DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.FAILED, "100 coins")
        withStorage { storage ->
            for (operationId in listOf("op-claimed", "op-unknown", "op-failed")) {
                storage.recordOpenOperation(receiptCreate(operationId, "req-$operationId", playerId, "rare"), debitVirtualKeys = false)
                storage.updateOpenOperation(operationId, OpenOperationState.RECOVERABLE, prizeId = "a")
                val steps = if (operationId == "op-failed") failedSteps else pendingSteps
                storage.updateOpenReceipt(operationId, OpenReceiptUpdate(deliverySteps = steps))
            }

            storage.settleClaim(
                playerId,
                listOf(kept, keptOlder),
                listOf(
                    ClosedOperation("op-claimed"),
                    ClosedOperation("op-unknown", unknown = true),
                    ClosedOperation("op-failed"),
                    ClosedOperation("op-gone"),
                ),
            )

            assertEquals(listOf(kept.copy(id = 0), keptOlder.copy(id = 0)), storage.getPendingPrizes(playerId).map { it.copy(id = 0) })
            val claimed = requireNotNull(storage.findOpenOperationByRequest("req-op-claimed", playerId, "rare"))
            assertEquals(OpenOperationState.DELIVERED, claimed.state)
            assertEquals(pendingSteps.map { it.copy(status = DeliveryStepStatus.CONFIRMED) }, claimed.deliverySteps)
            val unknown = requireNotNull(storage.findOpenOperationByRequest("req-op-unknown", playerId, "rare"))
            assertEquals(OpenOperationState.RECOVERABLE, unknown.state)
            assertEquals(
                listOf(pendingSteps[0]) + pendingSteps.drop(1).map { it.copy(status = DeliveryStepStatus.ATTEMPTED) },
                unknown.deliverySteps,
            )
            val failed = requireNotNull(storage.findOpenOperationByRequest("req-op-failed", playerId, "rare"))
            assertEquals(OpenOperationState.RECOVERABLE, failed.state)
            assertEquals(
                pendingSteps.map { it.copy(status = DeliveryStepStatus.CONFIRMED) } + failedSteps.last(),
                failed.deliverySteps,
            )
            val steps = database.rows().getValue("open_operation_steps")
            assertTrue(
                steps.any { it.contains("op-claimed") && it.contains(OpenOperationState.DELIVERED.name) && it.contains(TaffyStorage.CLAIMED_STEP) },
            ) { steps.toString() }
            assertTrue(
                steps.any {
                    it.contains("op-unknown") && it.contains(OpenOperationState.RECOVERABLE.name) &&
                        it.contains(TaffyStorage.CLAIMED_UNKNOWN_STEP)
                },
            ) { steps.toString() }
            assertTrue(
                steps.any {
                    it.contains("op-failed") && it.contains(OpenOperationState.RECOVERABLE.name) &&
                        it.contains(TaffyStorage.CLAIMED_INCOMPLETE_STEP)
                },
            ) { steps.toString() }
            assertFalse(steps.any { it.contains("op-gone") }) { steps.toString() }
        }
    }

    @Test
    fun `concurrent claims of one pending prize from the command, the menu and other servers deliver it once`() = runTest {
        val playerId = UUID.randomUUID()
        val player = claimant(playerId)
        val ran = AtomicInteger()
        mockkStatic(Bukkit::class)
        try {
            stubCommands(player) { ran.incrementAndGet() > 0 }
            withStorage { storage ->
                storage.recordOpenOperation(receiptCreate("op-race", "req-race", playerId, "rare"), debitVirtualKeys = false)
                storage.updateOpenOperation("op-race", OpenOperationState.RECOVERABLE, prizeId = "a")
                storage.updateOpenReceipt(
                    "op-race",
                    OpenReceiptUpdate(deliverySteps = listOf(DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "say %player%"))),
                )
                storage.addPendingSnapshot(playerId, "rare", "a", PrizeSnapshot(commands = listOf("say %player%")), "op-race")
                // The command and the menu share the server's claim service; each other contender is a server of its own.
                val server = ClaimService(storage, mockk(), FakeDispatcher()) { _, _ -> }

                val summaries = RaceRunner.race(RACE_CONTENDERS) { index ->
                    val claims = if (index % 2 == 0) server else ClaimService(storage, mockk(), FakeDispatcher()) { _, _ -> }
                    runBlocking { claims.claimPending(player) }
                }

                assertEquals(1, ran.get())
                assertEquals(1, summaries.sumOf { it.delivered }) { summaries.toString() }
                assertEquals(0, summaries.sumOf { it.remaining }) { summaries.toString() }
                assertEquals(emptyList<PendingPrize>(), storage.getPendingPrizes(playerId))
                val receipt = requireNotNull(storage.findOpenOperationByRequest("req-race", playerId, "rare"))
                assertEquals(OpenOperationState.DELIVERED, receipt.state)
                assertEquals(DeliveryStepStatus.CONFIRMED, receipt.deliverySteps.single().status)
            }
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a pending prize queued while a claim runs is kept beside the part the claim kept`() = runTest {
        val playerId = UUID.randomUUID()
        val player = claimant(playerId)
        val wonAt = Instant.parse("2026-03-04T05:06:07Z")
        mockkStatic(Bukkit::class)
        try {
            withStorage { storage ->
                stubCommands(player) { command ->
                    if (command == "say first") {
                        runBlocking {
                            storage.addPendingSnapshot(playerId, "rare", "queued", PrizeSnapshot(commands = listOf("say queued")), null)
                        }
                    }
                    command != "say refused"
                }
                storage.settleClaim(
                    playerId,
                    listOf(PendingPrize("rare", "won", wonAt, snapshot = PrizeSnapshot(commands = listOf("say first", "say refused")))),
                    emptyList(),
                )

                val summary = ClaimService(storage, mockk(), FakeDispatcher()) { _, _ -> }.claimPending(player)

                assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), summary)
                val pending = storage.getPendingPrizes(playerId)
                assertEquals(listOf("won", "queued"), pending.map { it.prizeId })
                assertEquals(wonAt, pending.first().createdAt)
                assertEquals(
                    listOf(PrizeSnapshot(commands = listOf("say refused")), PrizeSnapshot(commands = listOf("say queued"))),
                    pending.map { it.snapshot },
                )
            }
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    /** An online player [playerId] named Alex. */
    private fun claimant(playerId: UUID): Player {
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns playerId
        every { player.name } returns "Alex"
        return player
    }

    /**
     * Has the mocked [Bukkit] find [player] online and run each console command through [run], which returns whether
     * the command ran. Call with [Bukkit] mocked.
     */
    private fun stubCommands(player: Player, run: (String) -> Boolean) {
        val playerId = player.uniqueId
        every { Bukkit.getPlayer(playerId) } returns player
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.dispatchCommand(any(), any()) } answers { run(secondArg()) }
    }

    @Test
    fun `upsert and remove crate anchors`() = runTest {
        withStorage { storage ->
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            storage.upsertCrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            storage.upsertCrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            val anchor = storage.getCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            assertNotNull(anchor)
            assertEquals("beta", anchor!!.crateId)
            assertEquals(1, storage.listCrateAnchors().size)
            assertTrue(storage.removeCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3))
            assertFalse(storage.removeCrateAnchor(worldKey = "minecraft:world", x = 1, y = 2, z = 3))
            assertEquals(0, storage.listCrateAnchors().size)
        }
    }

    @Test
    fun `tryConsumeVirtualKeys consumes atomically when balance is sufficient`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            storage.setVirtualKeys(playerId, crateId, 5)

            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 3))
            assertEquals(2, storage.getVirtualKeys(playerId, crateId))

            assertFalse(storage.tryConsumeVirtualKeys(playerId, crateId, 3))
            assertEquals(2, storage.getVirtualKeys(playerId, crateId))

            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 2))
            assertEquals(0, storage.getVirtualKeys(playerId, crateId))
            assertFalse(storage.tryConsumeVirtualKeys(playerId, "unknown", 1))
            assertTrue(storage.tryConsumeVirtualKeys(playerId, "unknown", 0))
        }
    }

    @Test
    fun `addVirtualKeys adds to the stored balance and keeps it between zero and the largest int`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addVirtualKeys(playerId, "alpha", 4)
            storage.addVirtualKeys(playerId, "alpha", 3)
            assertEquals(7, storage.getVirtualKeys(playerId, "alpha"))

            storage.addVirtualKeys(playerId, "alpha", -10)
            assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))

            storage.addVirtualKeys(playerId, "beta", -2)
            assertEquals(0, storage.getVirtualKeys(playerId, "beta"))

            storage.addVirtualKeys(playerId, "gamma", Int.MAX_VALUE)
            storage.addVirtualKeys(playerId, "gamma", Int.MAX_VALUE)
            assertEquals(Int.MAX_VALUE, storage.getVirtualKeys(playerId, "gamma"))
        }
    }

    @Test
    fun `takeVirtualKeys takes from the stored balance and leaves zero when it holds fewer`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "alpha", 7)
            storage.takeVirtualKeys(playerId, "alpha", 3)
            assertEquals(4, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "alpha", 0)
            storage.takeVirtualKeys(playerId, "alpha", -2)
            assertEquals(4, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "alpha", 10)
            assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))

            storage.takeVirtualKeys(playerId, "beta", 1)
            assertEquals(0, storage.getVirtualKeys(playerId, "beta"))
        }
    }

    @Test
    fun `incrementPityCount counts up from zero and stops at the largest int`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            assertEquals(1, storage.incrementPityCount(playerId, "alpha"))
            assertEquals(2, storage.incrementPityCount(playerId, "alpha"))
            assertEquals(2, storage.getPityCount(playerId, "alpha"))

            storage.setPityCount(playerId, "alpha", 0)
            assertEquals(1, storage.incrementPityCount(playerId, "alpha"))

            storage.setPityCount(playerId, "beta", Int.MAX_VALUE)
            assertEquals(Int.MAX_VALUE, storage.incrementPityCount(playerId, "beta"))
            assertEquals(0, storage.getPityCount(playerId, "gamma"))
        }
    }

    @Test
    fun `concurrent gives, takes and opens of one balance end at the exact total`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())
            val pity = StorageBackedPityTracker(storage)
            keys.setVirtualKeys(playerId, crateId, RACE_START)

            val pityCounts = RaceRunner.race(RACE_CONTENDERS * 3) { index ->
                runBlocking {
                    when (index % 3) {
                        0 -> {
                            keys.giveVirtualKeys(playerId, crateId, RACE_GIVE)
                            null
                        }
                        1 -> {
                            keys.takeVirtualKeys(playerId, crateId, RACE_TAKE)
                            null
                        }
                        else -> {
                            assertTrue(storage.tryConsumeVirtualKeys(playerId, crateId, 1))
                            pity.increment(playerId, crateId)
                        }
                    }
                }
            }.filterNotNull()

            val expected = RACE_START + RACE_CONTENDERS * (RACE_GIVE - RACE_TAKE - 1)
            assertEquals(expected, keys.getVirtualKeys(playerId, crateId))
            assertEquals(RACE_CONTENDERS, pity.current(playerId, crateId))
            assertEquals((1..RACE_CONTENDERS).toList(), pityCounts.sorted())
        }
    }

    @Test
    fun `concurrent gives to a balance that has no row yet lose no key`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())

            RaceRunner.race(RACE_CONTENDERS) { runBlocking { keys.giveVirtualKeys(playerId, "fresh", RACE_GIVE) } }

            assertEquals(RACE_CONTENDERS * RACE_GIVE, keys.getVirtualKeys(playerId, "fresh"))
        }
    }

    @Test
    fun `a take never restores a key that an open consumed at the same time`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val start = RACE_CONTENDERS / 2
        withStorage { storage ->
            val keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>())
            keys.setVirtualKeys(playerId, crateId, start)

            val opened = RaceRunner.race(RACE_CONTENDERS * 2) { index ->
                runBlocking {
                    if (index % 2 == 0) {
                        storage.tryConsumeVirtualKeys(playerId, crateId, 1)
                    } else {
                        keys.takeVirtualKeys(playerId, crateId, 1)
                        false
                    }
                }
            }.count { it }

            assertEquals(0, keys.getVirtualKeys(playerId, crateId))
            assertTrue(opened <= start) { "$opened opens consumed keys from a balance of $start" }
        }
    }

    @Test
    fun `writing the value a row already holds keeps it`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val openAt = Instant.parse("2026-02-03T04:05:06.007Z")
        withStorage { storage ->
            repeat(2) {
                storage.setVirtualKeys(playerId, crateId, 6)
                storage.setPityCount(playerId, crateId, 2)
                storage.setCooldown(playerId, crateId, openAt)
            }
            storage.setVirtualKeys(playerId, crateId, -1)

            assertEquals(0, storage.getVirtualKeys(playerId, crateId))
            assertEquals(2, storage.getPityCount(playerId, crateId))
            assertEquals(openAt, storage.getCooldown(playerId, crateId))
            assertNull(storage.getCooldown(playerId, "other"))
            assertEquals(0, storage.getPityCount(playerId, "other"))
        }
    }

    @Test
    fun `a receipt with a virtual key debit takes the keys and writes the receipt and its first step together`() = runTest {
        val playerId = UUID.randomUUID()
        val reservations = listOf(LimitReservation(LimitReservation.MAX_PULLS, 3, 10))
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "legendary", 3)

            val written = storage.recordOpenOperation(
                receiptCreate("op-1", "req-1", playerId, "legendary", keysDebited = 2, limitReservations = reservations),
                debitVirtualKeys = true,
            )

            assertEquals(1, storage.getVirtualKeys(playerId, "legendary"))
            val stored = storage.findOpenOperationByRequest("req-1", playerId, "legendary")
            assertEquals(written, stored)
            assertEquals("op-1", stored!!.operationId)
            assertEquals(OpenOperationState.KEY_CONSUMED, stored.state)
            assertEquals("Alex", stored.playerName)
            assertEquals("a".repeat(64), stored.contentHash)
            assertEquals(1, stored.selectorVersion)
            assertEquals(2, stored.keysDebited)
            assertEquals(0, BigDecimal.ZERO.compareTo(stored.amountCharged))
            assertEquals(reservations, stored.limitReservations)
            assertNull(stored.pityBefore)
            assertNull(stored.rollSeed)
            assertEquals(emptyList<DeliveryStep>(), stored.deliverySteps)
            assertEquals(listOf("KEY_CONSUMED key consumed"), steps("op-1"))
        }
    }

    @Test
    fun `a receipt whose virtual key debit finds too few keys writes nothing`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "legendary", 1)

            assertNull(
                storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "legendary", keysDebited = 2), true),
            )

            assertEquals(1, storage.getVirtualKeys(playerId, "legendary"))
            assertEquals(emptyList<OpenOperation>(), storage.listRecentOpenOperations(10))
            assertEquals(emptyList<String>(), steps("op-1"))
        }
    }

    @Test
    fun `a second receipt with the same request id is refused and its key debit rolls back`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "legendary", 5)
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "legendary"), debitVirtualKeys = true)

            assertThrows<Exception> {
                storage.recordOpenOperation(receiptCreate("op-2", "req-1", playerId, "legendary"), debitVirtualKeys = true)
            }

            assertEquals(4, storage.getVirtualKeys(playerId, "legendary"))
            assertEquals(listOf("op-1"), storage.listRecentOpenOperations(10).map { it.operationId })
            assertEquals(emptyList<String>(), steps("op-2"))
        }
    }

    @Test
    fun `the database rejects a row whose request id another row has`() = runTest {
        withStorage { storage ->
            storage.recordOpenOperation(
                receiptCreate("op-1", "req-1", UUID.randomUUID(), "legendary", state = OpenOperationState.FAILED),
                debitVirtualKeys = false,
            )
        }

        database.connect().use { connection ->
            assertThrows<SQLException> {
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO open_operations (operation_id, request_id, uuid, crate_id, key_type, state, " +
                            "created_at, updated_at) SELECT 'op-2', request_id, uuid, crate_id, key_type, state, " +
                            "created_at, updated_at FROM open_operations WHERE operation_id = 'op-1'",
                    )
                }
            }
        }
        assertEquals(1, database.rows().getValue("open_operations").size)
    }

    @Test
    fun `concurrent receipts with one request id debit the keys once`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "legendary", RACE_START)

            val written = RaceRunner.race(RACE_CONTENDERS) { index ->
                runBlocking {
                    runCatching {
                        storage.recordOpenOperation(receiptCreate("op-$index", "req-1", playerId, "legendary"), true)
                    }.getOrNull()
                }
            }.count { it != null }

            assertEquals(1, written)
            assertEquals(RACE_START - 1, storage.getVirtualKeys(playerId, "legendary"))
            assertEquals(1, storage.listRecentOpenOperations(500).size)
        }
    }

    @Test
    fun `concurrent receipts debit each key once and write one receipt per debit`() = runTest {
        val playerId = UUID.randomUUID()
        val start = RACE_CONTENDERS / 2
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "legendary", start)

            val written = RaceRunner.race(RACE_CONTENDERS) { index ->
                runBlocking { storage.recordOpenOperation(receiptCreate("op-$index", "req-$index", playerId, "legendary"), true) }
            }.count { it != null }

            assertEquals(start, written)
            assertEquals(0, storage.getVirtualKeys(playerId, "legendary"))
            assertEquals(start, storage.listRecentOpenOperations(500).size)
        }
    }

    @Test
    fun `a receipt update sets the fields given and keeps the others`() = runTest {
        val playerId = UUID.randomUUID()
        val steps = listOf(
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 1: DIAMOND x2"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "give %player% diamond \"quoted\""),
            DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.FAILED),
        )
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "legendary"), debitVirtualKeys = false)

            storage.updateOpenReceipt("op-1", OpenReceiptUpdate(amountCharged = BigDecimal("12.5")))
            storage.updateOpenReceipt(
                "op-1",
                OpenReceiptUpdate(
                    pityBefore = 4,
                    pityAfter = 0,
                    rollValue = 0.123456789012345,
                    rollSeed = Long.MIN_VALUE + 7,
                    effectiveChance = 1.0 / 3.0,
                ),
            )
            val updated = storage.updateOpenReceipt("op-1", OpenReceiptUpdate(deliverySteps = steps))

            assertEquals(updated, storage.findOpenOperationByRequest("req-1", playerId, "legendary"))
            assertEquals(BigDecimal("12.5000"), updated.amountCharged)
            assertEquals(4, updated.pityBefore)
            assertEquals(0, updated.pityAfter)
            assertEquals(0.123456789012345, updated.rollValue)
            assertEquals(Long.MIN_VALUE + 7, updated.rollSeed)
            assertEquals(1.0 / 3.0, updated.effectiveChance)
            assertEquals(steps, updated.deliverySteps)
            assertEquals(1, updated.keysDebited)
            assertEquals("Alex", updated.playerName)
            assertThrows<NoSuchElementException> { storage.updateOpenReceipt("missing", OpenReceiptUpdate(pityAfter = 1)) }
        }
    }

    @Test
    fun `a receipt accepts interaction request ids longer than the legacy operation id limit`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "slate"
        val requestId = "interact:$playerId:$crateId:12345678901234567890"
        assertTrue(requestId.length > 64)
        withStorage { storage ->
            val operation = storage.recordOpenOperation(
                receiptCreate(UUID.randomUUID().toString(), requestId, playerId, crateId, KeyType.Physical),
                debitVirtualKeys = false,
            )

            assertEquals(requestId, operation!!.requestId)
            assertEquals(operation, storage.findOpenOperationByRequest(requestId, playerId, crateId))
            assertNull(storage.findOpenOperationByRequest(requestId, UUID.randomUUID(), crateId))
        }
    }

    @Test
    fun `open operation updates and audit list work`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val created = storage.recordOpenOperation(receiptCreate("op-10", "req-10", playerId, crateId), false)!!
            val updated = storage.updateOpenOperation(
                operationId = created.operationId,
                state = OpenOperationState.DELIVERED,
                prizeId = "p1",
                errorMessage = null,
            )
            storage.appendOpenOperationStep(created.operationId, OpenOperationState.DELIVERED, "done")

            assertEquals(OpenOperationState.DELIVERED, updated.state)
            assertEquals("p1", updated.prizeId)
            assertEquals(created.createdAt, updated.createdAt)
            val recent = storage.listRecentOpenOperations(5)
            assertEquals(listOf(updated), recent)
            assertEquals(listOf("KEY_CONSUMED key consumed", "DELIVERED done"), steps("op-10"))

            val failed = storage.updateOpenOperation(created.operationId, OpenOperationState.FAILED, errorMessage = "boom")
            assertEquals(OpenOperationState.FAILED, failed.state)
            assertNull(failed.prizeId)
            assertEquals("boom", failed.errorMessage)
            assertThrows<NoSuchElementException> {
                storage.updateOpenOperation("missing", OpenOperationState.FAILED)
            }
        }
    }

    @Test
    fun `migration 8 gives receipts without a request id or sharing one a legacy request id and leaves new fields empty`() =
        runTest {
            val alex = UUID.randomUUID()
            val legacy = listOf(
                "op-a" to "req-shared",
                "op-b" to "req-shared",
                "req-own" to "req-own",
                "op-c" to "req-own",
                "op-null" to null,
                "op-empty" to "",
                "op-kept" to "req-kept",
            )
            val before = Storage.start(
                storagePlugin(dataPath),
                ErrorReports(),
                database.settings,
                TaffyStorage.MIGRATIONS.filter { it.version() <= 7 },
                TaffyStorage.BASELINE,
                Clock.systemUTC(),
            ).await()
            try {
                before.async(
                    TxWork { tx ->
                        legacy.forEachIndexed { index, (operationId, requestId) ->
                            tx.update(
                                "INSERT INTO open_operations (operation_id, request_id, uuid, crate_id, key_type, state, " +
                                    "prize_id, error_message, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            ) {
                                it.text(operationId).text(requestId).uuid(alex).text("legendary").text("VIRTUAL")
                                    .text("DELIVERED").text("p1").text(null).integer(index.toLong()).integer(index.toLong())
                            }
                        }
                    },
                ).await()
            } finally {
                before.close(TaffyStorage.CLOSE_DRAIN)
            }

            withStorage { storage ->
                val receipts = storage.listRecentOpenOperations(500).associate { it.operationId to it.requestId }
                assertEquals(
                    mapOf(
                        "op-a" to "legacy:op-a",
                        "op-b" to "legacy:op-b",
                        "req-own" to "req-own",
                        "op-c" to "legacy:op-c",
                        "op-null" to "legacy:op-null",
                        "op-empty" to "legacy:op-empty",
                        "op-kept" to "req-kept",
                    ),
                    receipts,
                )
                val kept = storage.findOpenOperationByRequest("req-kept", alex, "legendary")!!
                assertEquals(OpenOperationState.DELIVERED, kept.state)
                assertEquals("p1", kept.prizeId)
                assertNull(kept.playerName)
                assertNull(kept.contentHash)
                assertNull(kept.selectorVersion)
                assertNull(kept.keysDebited)
                assertNull(kept.amountCharged)
                assertNull(kept.pityBefore)
                assertNull(kept.rollValue)
                assertNull(kept.rollSeed)
                assertNull(kept.effectiveChance)
                assertEquals(emptyList<LimitReservation>(), kept.limitReservations)
                assertEquals(emptyList<DeliveryStep>(), kept.deliverySteps)
                assertThrows<Exception> {
                    storage.recordOpenOperation(receiptCreate("op-new", "req-kept", alex, "legendary"), false)
                }
            }
        }

    /** The steps of the receipt [operationId], oldest first, each as its state and message. */
    private fun steps(operationId: String): List<String> = database.connect().use { connection ->
        connection.prepareStatement(
            "SELECT state, message FROM open_operation_steps WHERE operation_id = ? ORDER BY id",
        ).use { statement ->
            statement.setString(1, operationId)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) add("${result.getString(1)} ${result.getString(2)}")
                }
            }
        }
    }

    @Test
    fun `latest open and aggregate counters are queryable`() = runTest {
        val alpha = UUID.randomUUID()
        val beta = UUID.randomUUID()
        withStorage { storage ->
            storage.logOpen(alpha, "astral", "p1", "Astral Blade", KeyType.Virtual)
            storage.logOpen(beta, "astral", "p2", "Astral Crown", KeyType.Physical)
            storage.logOpen(alpha, "nebula", "p3", "Nebula Dust", KeyType.Virtual)

            val latestAstral = storage.getLatestOpen("astral")
            assertNotNull(latestAstral)
            assertEquals(beta, latestAstral!!.uuid)
            assertEquals("Astral Crown", latestAstral.prizeName)
            assertEquals(KeyType.Physical, latestAstral.keyType)

            val latestAlphaAstral = storage.getLatestOpen(alpha, "astral")
            assertNotNull(latestAlphaAstral)
            assertEquals("Astral Blade", latestAlphaAstral!!.prizeName)
            assertNull(storage.getLatestOpen(beta, "nebula"))
            assertNull(storage.getLatestOpen("void"))

            assertEquals(2, storage.countTotalOpens(alpha))
            assertEquals(2, storage.countTotalOpens("astral"))
            assertEquals(0, storage.countTotalOpens("void"))

            val winners = storage.listRecentWinners("astral", 5)
            assertEquals(listOf(beta, alpha), winners.map { it.uuid })

            val history = storage.listOpenHistory(alpha, 10)
            assertEquals(listOf("p3", "p1"), history.map { it.prizeId })
            assertEquals(listOf("p3"), storage.listOpenHistory(alpha, 1).map { it.prizeId })
        }
    }

    @Test
    fun `diagnostics give the database, its pools and the driver of its connections, and no server value`() = runTest {
        val expectedDriver = database.connect().use { "${it.metaData.driverName} ${it.metaData.driverVersion}" }
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        storage.initialize()
        val lines = try {
            storage.diagnosticsOnceDriverRead()
        } finally {
            storage.shutdown()
        }

        val pools = if (database.dialect == Dialect.SQLITE) listOf("Write pool", "Read pool") else listOf("Pool")
        assertEquals(listOf("Database", "State") + pools + "Driver", lines.map { it.label() })
        assertEquals(DATABASE_NAMES.getValue(database.dialect), lines[0].value())
        assertEquals("open", lines[1].value())
        assertEquals(expectedDriver, lines.last().value())
        assertHoldsNoServerValue(lines, database.settings)
        val closed = storage.diagnostics()
        assertEquals("closed", closed[1].value())
        assertEquals(expectedDriver, closed.last().value())
    }

    @Test
    fun `a start the database refuses gives the failed-to-start line and no server value`() = runTest {
        val refused = refusedSettings()
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), refused)

        val failure = assertThrows<Exception> { storage.initialize() }

        assertTrue(TaffyStorage.isDatabaseFailure(failure)) { failure.stackTraceToString() }
        val lines = storage.diagnostics()
        assertEquals(1, lines.size) { lines.toString() }
        assertTrue(lines.single().plain().startsWith("State: failed to start: ")) { lines.toString() }
        assertHoldsNoServerValue(lines, refused)
        storage.shutdown()
    }

    @Test
    fun `slate backup copies a SQLite database, and on a database server names the server's own tools`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(UUID.randomUUID(), "alpha", 3)

            val (sender, messages) = runSlateCommand("slate backup", storage)

            if (database.dialect == Dialect.SQLITE) {
                val copies = dataPath.resolve("backups").listDirectoryEntries()
                assertEquals(1, copies.size) { copies.toString() }
                assertTrue(copies.single().name.matches(Regex("""manual-admin-\d{8}-\d{6}\.db"""))) { copies.toString() }
                verify { messages.send(sender, MessageKeys.BACKUP_CREATED, mapOf("file" to copies.single().fileName)) }
            } else {
                val name = DATABASE_NAMES.getValue(database.dialect)
                verify { messages.send(sender, MessageKeys.BACKUP_SERVER_DATABASE, mapOf("database" to name)) }
                assertFalse(Files.exists(dataPath.resolve("backups")))
            }
        }
    }

    @Test
    fun `slate restore restores a SQLite backup, and on a database server names the server's own tools`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "alpha", 9)
            val copy = if (database.dialect == Dialect.SQLITE) storage.backup(AdminActions.BACKUP_LABEL) else null
            storage.setVirtualKeys(playerId, "alpha", 2)
            val name = copy?.name ?: "slate-1765793700.db.bak"

            val (sender, messages) = runSlateCommand("slate restore $name", storage)

            if (copy != null) {
                verify { messages.send(sender, MessageKeys.RESTORE_STARTED, mapOf("file" to name)) }
                verify { messages.send(sender, MessageKeys.RESTORE_RESTORED, match { it["file"] == name }) }
                assertEquals(9, storage.getVirtualKeys(playerId, "alpha"))
            } else {
                val serverName = DATABASE_NAMES.getValue(database.dialect)
                verify { messages.send(sender, MessageKeys.RESTORE_SERVER_DATABASE, mapOf("database" to serverName)) }
                assertEquals(2, storage.getVirtualKeys(playerId, "alpha"))
            }
        }
    }

    /**
     * Runs [command] through Slate's command tree as a sender with every permission, with [storage] as the storage of
     * the enabled Slate, and waits for the coroutines the command launched. Returns the sender and the messages Slate
     * sent through.
     */
    private suspend fun runSlateCommand(command: String, storage: TaffyStorage): Pair<CommandSender, SlateMessages> {
        val messages = mockk<SlateMessages>(relaxed = true)
        val plugin = mockk<SlatePlugin>()
        every { plugin.storageService } returns storage
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } returns true
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        val launched = SupervisorJob()
        mockkObject(SlateAPI)
        try {
            every { SlateAPI.plugin() } returns plugin
            every { SlateAPI.messages() } returns messages
            every { SlateAPI.pluginScope() } returns CoroutineScope(launched + Dispatchers.IO)
            every { SlateAPI.anchorService() } returns null
            every { SlateAPI.displayService() } returns null
            val dispatcher = CommandDispatcher<CommandSourceStack>()
            dispatcher.root.addChild(SlateCommands.adminRoot())
            dispatcher.execute(command, source)
            launched.children.toList().forEach { it.join() }
        } finally {
            unmockkObject(SlateAPI)
        }
        return sender to messages
    }

    /** Settings the database refuses: on SQLite a database file that is a folder, on a server a wrong password. */
    private fun refusedSettings(): StorageSettings {
        val server = database.settings.server()
        if (server == null) {
            Files.createDirectories(dataPath.resolve(SQLITE_FILE))
            return database.settings
        }
        return StorageSettings.server(
            database.dialect,
            StorageSettings.Server.of(
                server.host(),
                server.port(),
                server.database(),
                server.user(),
                "not-the-password-${UUID.randomUUID()}",
                StorageSettings.SslMode.DISABLE,
            ),
        )
    }

    /** Checks that no line names the server's host, user or password, or the path of a SQLite database. */
    private fun assertHoldsNoServerValue(lines: List<DiagnosticReport.Line>, settings: StorageSettings) {
        val text = lines.joinToString("\n") { it.plain() }
        val server = settings.server()
        if (server == null) {
            assertFalse(text.contains(dataPath.toAbsolutePath().toString())) { text }
            assertFalse(text.contains(SQLITE_FILE)) { text }
            return
        }
        assertFalse(text.contains(server.host(), ignoreCase = true)) { text }
        assertFalse(text.contains(server.user())) { text }
        assertFalse(text.contains(server.password())) { text }
    }

    private suspend fun withStorage(block: suspend (TaffyStorage) -> Unit) {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        try {
            storage.initialize()
            block(storage)
        } finally {
            storage.shutdown()
        }
    }

    private companion object {
        const val RACE_CONTENDERS = 100
        const val RACE_START = 1_000
        const val RACE_GIVE = 5
        const val RACE_TAKE = 2

        val DATABASE_NAMES = mapOf(
            Dialect.SQLITE to "SQLite",
            Dialect.MYSQL to "MySQL",
            Dialect.MARIADB to "MariaDB",
            Dialect.POSTGRES to "PostgreSQL",
        )

        val SLATE_TABLES = setOf(
            "virtual_keys",
            "pity",
            "cooldowns",
            "open_log",
            "pending_prizes",
            "crate_anchors",
            "open_operations",
            "open_operation_steps",
            "slate_currencies",
            "slate_currency_balances",
            "slate_currency_transactions",
        )
    }
}
