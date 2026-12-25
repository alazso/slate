package so.alaz.slate.storage

import com.mojang.brigadier.CommandDispatcher
import io.mockk.coEvery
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
import java.util.concurrent.CopyOnWriteArrayList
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
import org.bukkit.OfflinePlayer
import org.bukkit.Server
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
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
import so.alaz.slate.command.sub.KeyCommand
import so.alaz.slate.command.sub.PlayerLookup
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.crate.anchor.CrateAnchorRemoval
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.key.KeyDropLocation
import so.alaz.slate.key.KeyGives
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.key.PhysicalKeyDelivery
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.OpenRecovery
import so.alaz.slate.opening.RecoverySummary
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
import so.alaz.taffy.test.CapturedLog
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
                SnapshotItem.Stack("AAEC", 5, filled = true),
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
    fun `a take holds each named pending prize once and takes nothing when one is taken`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            for (prizeId in listOf("a", "b", "c")) {
                storage.addPendingSnapshot(playerId, "rare", prizeId, PrizeSnapshot(commands = listOf("say $prizeId")), null)
            }
            val (a, b, c) = storage.getPendingPrizes(playerId)

            storage.takePendingPrizes(playerId, listOf(a.id), "claim-1", TEST_SERVER_ID)
            val gone = runCatching { storage.takePendingPrizes(playerId, listOf(b.id, a.id), "claim-2", TEST_SERVER_ID) }.exceptionOrNull()
            val otherPlayer = runCatching { storage.takePendingPrizes(UUID.randomUUID(), listOf(c.id), "claim-3", TEST_SERVER_ID) }.exceptionOrNull()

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
                "claim-1",
                emptyList(),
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
                val server = ClaimService(storage, mockk(), FakeDispatcher()) { _, _, _ -> }

                val summaries = RaceRunner.race(RACE_CONTENDERS) { index ->
                    val claims = if (index % 2 == 0) server else ClaimService(storage, mockk(), FakeDispatcher()) { _, _, _ -> }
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
                    "seed",
                    emptyList(),
                    listOf(PendingPrize("rare", "won", wonAt, snapshot = PrizeSnapshot(commands = listOf("say first", "say refused")))),
                    emptyList(),
                )

                val summary = ClaimService(storage, mockk(), FakeDispatcher()) { _, _, _ -> }.claimPending(player)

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
    fun `an advance moves a receipt only from the states it names and writes the parts of its transition with it`() = runTest {
        val playerId = UUID.randomUUID()
        val snapshot = PrizeSnapshot(commands = listOf("say won"))
        val planned = listOf(DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PLANNED, "say won"))
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "rare", keysDebited = 2), debitVirtualKeys = false)

            val notCharging = runCatching {
                storage.advanceOpenOperation(
                    "op-1",
                    setOf(OpenOperationState.CHARGING),
                    OpenTransition(OpenOperationState.FAILED, "refunded", creditVirtualKeys = 2),
                )
            }.exceptionOrNull()
            val selected = storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "prize selected",
                    prizeId = "won",
                    update = OpenReceiptUpdate(deliverySteps = planned, prizeSnapshot = snapshot),
                    openLog = OpenLogEntry("won", "Won", KeyType.Virtual),
                ),
            )
            val kept = storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.PRIZE_SELECTED),
                OpenTransition(OpenOperationState.RECOVERABLE, "kept pending", errorMessage = "player left", pending = snapshot),
            )
            val keptAgain = runCatching {
                storage.advanceOpenOperation(
                    "op-1",
                    setOf(OpenOperationState.PRIZE_SELECTED),
                    OpenTransition(OpenOperationState.RECOVERABLE, "kept pending", pending = snapshot),
                )
            }.exceptionOrNull()
            val missing = runCatching {
                storage.advanceOpenOperation("op-none", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.FAILED))
            }.exceptionOrNull()

            assertTrue(notCharging is OpenOperationMovedException) { notCharging?.stackTraceToString().orEmpty() }
            assertEquals(OpenOperationState.KEY_CONSUMED, (notCharging as OpenOperationMovedException).actual)
            assertEquals(0, storage.getVirtualKeys(playerId, "rare"))
            assertEquals(OpenOperationState.PRIZE_SELECTED, selected.state)
            assertEquals("won", selected.prizeId)
            assertEquals(planned, selected.deliverySteps)
            assertEquals(snapshot, selected.prizeSnapshot)
            assertEquals(1, storage.countOpens(playerId, "rare"))
            assertEquals(OpenOperationState.RECOVERABLE, kept.state)
            assertEquals("player left", kept.errorMessage)
            assertEquals(snapshot, kept.prizeSnapshot)
            assertTrue(keptAgain is OpenOperationMovedException) { keptAgain?.stackTraceToString().orEmpty() }
            assertTrue(missing is OpenOperationMovedException && missing.actual == null) { missing?.stackTraceToString().orEmpty() }
            val pending = storage.getPendingPrizes(playerId).single()
            assertEquals(snapshot, pending.snapshot)
            assertEquals("op-1", pending.operationId)
            assertEquals(
                listOf("KEY_CONSUMED key consumed", "PRIZE_SELECTED prize selected", "RECOVERABLE kept pending"),
                steps("op-1"),
            )
        }
    }

    @Test
    fun `an advance that sets step statuses keeps the steps a claim settled since it read the receipt`() = runTest {
        val playerId = UUID.randomUUID()
        val snapshot = PrizeSnapshot(commands = listOf("say won"))
        val planned = listOf(
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "say won"),
            DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.ATTEMPTED, "7"),
        )
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.RECOVERABLE,
                    "kept pending",
                    prizeId = "won",
                    update = OpenReceiptUpdate(deliverySteps = planned),
                    pending = snapshot,
                ),
            )
            val row = storage.getPendingPrizes(playerId).single()
            storage.takePendingPrizes(playerId, listOf(row.id), "claim-1", TEST_SERVER_ID)
            storage.settleClaim(playerId, "claim-1", listOf(row.id), emptyList(), listOf(ClosedOperation("op-1")))

            val paid = storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.RECOVERABLE),
                OpenTransition(OpenOperationState.RECOVERABLE, "grants settled", stepStatuses = mapOf(1 to DeliveryStepStatus.CONFIRMED)),
            )

            assertEquals(OpenOperationState.DELIVERED, paid.state)
            assertEquals(planned.map { it.copy(status = DeliveryStepStatus.CONFIRMED) }, paid.deliverySteps)
            assertEquals("DELIVERED grants settled", steps("op-1").last())
        }
    }

    @Test
    fun `concurrent refunds of one receipt credit its keys once`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-race", "req-race", playerId, "rare", keysDebited = 3), debitVirtualKeys = false)

            val refunds = RaceRunner.race(RACE_CONTENDERS) {
                runBlocking {
                    runCatching {
                        storage.advanceOpenOperation(
                            "op-race",
                            setOf(OpenOperationState.KEY_CONSUMED),
                            OpenTransition(OpenOperationState.FAILED, "key refunded", creditVirtualKeys = 3),
                        )
                    }
                }
            }

            assertEquals(1, refunds.count { it.isSuccess })
            assertTrue(refunds.filter { it.isFailure }.all { it.exceptionOrNull() is OpenOperationMovedException })
            assertEquals(3, storage.getVirtualKeys(playerId, "rare"))
            assertEquals(OpenOperationState.FAILED, storage.findOpenOperationByRequest("req-race", playerId, "rare")!!.state)
        }
    }

    @Test
    fun `unfinished receipts are listed by server, state and age, and receipts of unknown outcome or no server for staff`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-consumed", "req-1", playerId, "rare"), debitVirtualKeys = false)
            storage.recordOpenOperation(
                receiptCreate("op-created", "req-2", playerId, "rare", keyType = KeyType.Physical, state = OpenOperationState.CREATED),
                debitVirtualKeys = false,
            )
            storage.recordOpenOperation(receiptCreate("op-unknown", "req-3", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation("op-unknown", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.UNKNOWN, "unknown"))
            storage.recordOpenOperation(receiptCreate("op-attempted", "req-4", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-attempted",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.RECOVERABLE,
                    "command threw",
                    update = OpenReceiptUpdate(
                        deliverySteps = listOf(DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.ATTEMPTED, "say won")),
                    ),
                ),
            )
            storage.recordOpenOperation(receiptCreate("op-delivering", "req-5", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-delivering",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "command started",
                    update = OpenReceiptUpdate(
                        deliverySteps = listOf(DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.ATTEMPTED, "say won")),
                    ),
                ),
            )
            storage.recordOpenOperation(receiptCreate("op-no-server", "req-6", playerId, "rare", serverId = null), debitVirtualKeys = false)
            storage.recordOpenOperation(receiptCreate("op-no-server-done", "req-7", playerId, "rare", serverId = null), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-no-server-done",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(OpenOperationState.FAILED, "refunded"),
            )
            storage.recordOpenOperation(receiptCreate("op-other-server", "req-8", playerId, "rare", serverId = "server-b"), debitVirtualKeys = false)
            val later = Instant.now().plusSeconds(60)
            val unfinishedStates = setOf(OpenOperationState.CREATED, OpenOperationState.KEY_CONSUMED)

            val unfinished = storage.listOpenOperations(unfinishedStates, later, TEST_SERVER_ID)
            val otherServer = storage.listOpenOperations(unfinishedStates, later, "server-b")
            val older = storage.listOpenOperations(setOf(OpenOperationState.KEY_CONSUMED), Instant.EPOCH, TEST_SERVER_ID)
            val unknown = storage.listUnknownOpenOperations(10)
            val stale = storage.listUnknownOpenOperations(10, staleBefore = later)
            val notStale = storage.listUnknownOpenOperations(10, staleBefore = Instant.EPOCH)

            assertEquals(setOf("op-consumed", "op-created"), unfinished.map { it.operationId }.toSet())
            assertEquals(TEST_SERVER_ID, unfinished.first().serverId)
            assertEquals(listOf("op-other-server"), otherServer.map { it.operationId })
            assertEquals(emptyList<OpenOperation>(), older)
            assertEquals(setOf("op-unknown", "op-attempted", "op-no-server"), unknown.map { it.operationId }.toSet())
            assertEquals(
                setOf("op-unknown", "op-attempted", "op-no-server", "op-consumed", "op-created", "op-delivering", "op-other-server"),
                stale.map { it.operationId }.toSet(),
            )
            assertEquals("server-b", stale.single { it.operationId == "op-other-server" }.serverId)
            assertEquals(unknown.map { it.operationId }.toSet(), notStale.map { it.operationId }.toSet())
        }
    }

    @Test
    fun `a move decided from a receipt read earlier is refused when the receipt changed since`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val command = DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PLANNED, "say won")
            storage.recordOpenOperation(receiptCreate("op-delivering", "req-1", playerId, "rare"), debitVirtualKeys = false)
            val selected = storage.advanceOpenOperation(
                "op-delivering",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(OpenOperationState.PRIZE_SELECTED, "selected", update = OpenReceiptUpdate(deliverySteps = listOf(command))),
            )
            storage.advanceOpenOperation(
                "op-delivering",
                setOf(OpenOperationState.PRIZE_SELECTED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    update = OpenReceiptUpdate(deliverySteps = listOf(command.copy(status = DeliveryStepStatus.ATTEMPTED))),
                ),
            )
            val recovered = { read: OpenOperation ->
                OpenTransition(
                    OpenOperationState.RECOVERABLE,
                    "recovered",
                    update = OpenReceiptUpdate(deliverySteps = listOf(command.copy(status = DeliveryStepStatus.PENDING))),
                    unchangedFrom = read,
                )
            }
            val staleSteps = runCatching {
                storage.advanceOpenOperation("op-delivering", setOf(OpenOperationState.PRIZE_SELECTED), recovered(selected))
            }.exceptionOrNull()

            storage.recordOpenOperation(receiptCreate("op-charged", "req-2", playerId, "rare"), debitVirtualKeys = false)
            val consumed = storage.listOpenOperations(setOf(OpenOperationState.KEY_CONSUMED), Instant.now().plusSeconds(60), TEST_SERVER_ID).single()
            storage.advanceOpenOperation("op-charged", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.CHARGING))
            storage.advanceOpenOperation(
                "op-charged",
                setOf(OpenOperationState.CHARGING),
                OpenTransition(OpenOperationState.KEY_CONSUMED, update = OpenReceiptUpdate(amountCharged = BigDecimal("5"))),
            )
            val staleCharge = runCatching {
                storage.advanceOpenOperation(
                    "op-charged",
                    setOf(OpenOperationState.KEY_CONSUMED),
                    OpenTransition(OpenOperationState.FAILED, "refunded", creditVirtualKeys = 1, unchangedFrom = consumed),
                )
            }.exceptionOrNull()

            assertTrue(staleSteps is OpenOperationMovedException && staleSteps.changed) { staleSteps?.stackTraceToString().orEmpty() }
            assertTrue(staleCharge is OpenOperationMovedException && staleCharge.changed) { staleCharge?.stackTraceToString().orEmpty() }
            assertEquals(0, storage.getVirtualKeys(playerId, "rare"))
            val current = storage.listOpenOperations(setOf(OpenOperationState.PRIZE_SELECTED), Instant.now().plusSeconds(60), TEST_SERVER_ID).single()
            val moved = storage.advanceOpenOperation("op-delivering", setOf(OpenOperationState.PRIZE_SELECTED), recovered(current))
            assertEquals(OpenOperationState.RECOVERABLE, moved.state)
        }
    }

    @Test
    fun `startup recovery gives back what a stopped claim never started and holds only the part it started`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addPendingSnapshot(playerId, "rare", "unstarted", PrizeSnapshot(commands = listOf("say unstarted")), "op-unstarted")
            storage.addPendingSnapshot(
                playerId,
                "rare",
                "started",
                PrizeSnapshot(commands = listOf("say first", "say second", "say third")),
                "op-started",
            )
            storage.addPendingSnapshot(playerId, "rare", "single", PrizeSnapshot(commands = listOf("say single")), "op-single")
            storage.addPendingSnapshot(playerId, "rare", "running", PrizeSnapshot(commands = listOf("say running")), "op-running")
            val (unstarted, started, single, running) = storage.getPendingPrizes(playerId)
            storage.takePendingPrizes(playerId, listOf(unstarted.id, started.id, single.id), "stopped:claim-1", TEST_SERVER_ID)
            storage.startPendingClaim(playerId, "stopped:claim-1", started, ClaimPart.COMMAND)
            val second = started.copy(snapshot = PrizeSnapshot(commands = listOf("say second", "say third")))
            storage.startPendingClaim(playerId, "stopped:claim-1", second, ClaimPart.COMMAND)
            storage.startPendingClaim(playerId, "stopped:claim-1", single, ClaimPart.COMMAND)
            storage.takePendingPrizes(playerId, listOf(running.id), "running:claim-2", TEST_SERVER_ID)
            storage.startPendingClaim(playerId, "running:claim-2", running, ClaimPart.COMMAND)
            val notHeld = runCatching {
                storage.startPendingClaim(playerId, "other:claim-3", started, ClaimPart.COMMAND)
            }.exceptionOrNull()

            val recovered = storage.recoverPendingClaims(TEST_SERVER_ID, "running:")
            val again = storage.recoverPendingClaims(TEST_SERVER_ID, "running:")
            val lateStart = runCatching {
                storage.startPendingClaim(playerId, "stopped:claim-1", unstarted, ClaimPart.COMMAND)
            }.exceptionOrNull()

            assertTrue(notHeld is PendingPrizeTakenException) { notHeld?.stackTraceToString().orEmpty() }
            assertEquals(
                setOf(
                    Triple("unstarted", listOf("say unstarted"), false),
                    Triple("started", listOf("say second"), true),
                    Triple("started", listOf("say third"), false),
                    Triple("single", listOf("say single"), true),
                ),
                recovered.map { Triple(it.prize.prizeId, it.prize.snapshot?.commands, it.unknown) }.toSet(),
            )
            assertEquals(emptyList<RecoveredClaim>(), again)
            assertTrue(lateStart is PendingPrizeTakenException) { lateStart?.stackTraceToString().orEmpty() }
            val pending = storage.getPendingPrizes(playerId)
            assertEquals(
                listOf("unstarted" to listOf("say unstarted"), "started" to listOf("say third")),
                pending.map { it.prizeId to it.snapshot?.commands },
            )
            assertEquals(listOf(false, true), pending.map { it.outcomeUnknown })
            assertEquals(listOf("op-unstarted", "op-started"), pending.map { it.operationId })
            val released = "${OpenOperationState.RECOVERABLE} ${TaffyStorage.CLAIM_RELEASED_STEP}"
            val unknownPart = "${OpenOperationState.RECOVERABLE} ${TaffyStorage.CLAIM_UNKNOWN_STEP}"
            val restReleased = "${OpenOperationState.RECOVERABLE} ${TaffyStorage.CLAIM_REST_RELEASED_STEP}"
            assertEquals(listOf(released), steps("op-unstarted"))
            assertEquals(listOf(unknownPart, restReleased), steps("op-started"))
            assertEquals(listOf(unknownPart), steps("op-single"))
            assertEquals(emptyList<String>(), steps("op-running"))
            assertTrue(
                listOf(released, unknownPart, restReleased).all { it.substringAfter(' ').startsWith(RECOVERED_STEP_PREFIX) },
            )
            assertEquals(
                setOf(Triple("started", listOf("say second"), "op-started"), Triple("single", listOf("say single"), "op-single")),
                storage.listUnknownClaims(10).map { Triple(it.prize.prizeId, it.prize.snapshot?.commands, it.prize.operationId) }.toSet(),
            )
            val settledRunning = runCatching {
                storage.settleClaim(playerId, "running:claim-2", listOf(running.id), emptyList(), emptyList())
            }.exceptionOrNull()
            assertNull(settledRunning)
            val settledStopped = runCatching {
                storage.settleClaim(playerId, "stopped:claim-1", listOf(unstarted.id), emptyList(), emptyList())
            }.exceptionOrNull()
            assertTrue(settledStopped is PendingPrizeTakenException) { settledStopped?.stackTraceToString().orEmpty() }
            assertEquals(listOf("unstarted", "started"), storage.getPendingPrizes(playerId).map { it.prizeId })
        }
    }

    @Test
    fun `startup recovery of a claim that started the items of an older pending prize gives back its commands`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.addPendingPrize(playerId, "rare", "legacy", null)
            val entry = storage.getPendingPrizes(playerId).single()
            storage.takePendingPrizes(playerId, listOf(entry.id), "stopped:claim-1", TEST_SERVER_ID)
            val owed = entry.copy(remaining = PendingParts(items = mapOf(0 to null, 1 to 3), commands = listOf(0, 2)))
            storage.startPendingClaim(playerId, "stopped:claim-1", owed, ClaimPart.ITEMS)

            storage.recoverPendingClaims(TEST_SERVER_ID, "running:")

            val pending = storage.getPendingPrizes(playerId).single()
            assertEquals(PendingParts(commands = listOf(0, 2)), pending.remaining)
            assertTrue(pending.outcomeUnknown)
            assertEquals(
                PendingParts(items = mapOf(0 to null, 1 to 3)),
                storage.listUnknownClaims(10).single().prize.remaining,
            )
        }
    }

    @Test
    fun `startup recovery of a claim that started a broadcast never sends it again and gives back the commands`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val snapshot = PrizeSnapshot(commands = listOf("say won"), broadcast = "<gold>%player%</gold> won")
            storage.addPendingSnapshot(playerId, "rare", "announced", snapshot, null)
            val entry = storage.getPendingPrizes(playerId).single()
            assertEquals(snapshot, entry.snapshot)
            storage.takePendingPrizes(playerId, listOf(entry.id), "stopped:claim-1", TEST_SERVER_ID)
            storage.startPendingClaim(playerId, "stopped:claim-1", entry, ClaimPart.BROADCAST)

            storage.recoverPendingClaims(TEST_SERVER_ID, "running:")

            val pending = storage.getPendingPrizes(playerId).single()
            assertEquals(PrizeSnapshot(commands = listOf("say won")), pending.snapshot)
            assertTrue(pending.outcomeUnknown)
            assertEquals(
                PrizeSnapshot(broadcast = "<gold>%player%</gold> won"),
                storage.listUnknownClaims(10).single().prize.snapshot,
            )
        }
    }

    @Test
    fun `startup recovery of one server leaves the openings and claims another server runs on the same database untouched`() = runTest {
        val playerId = UUID.randomUUID()
        val serverA = ServerIdentity(TEST_SERVER_ID)
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-charging", "req-1", playerId, "rare", keysDebited = 2), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-charging",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(OpenOperationState.CHARGING, "withdraw started"),
            )
            storage.recordOpenOperation(receiptCreate("op-selected", "req-2", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-selected",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "prize selected",
                    prizeId = "won",
                    update = OpenReceiptUpdate(
                        deliverySteps = listOf(DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PLANNED, "say won")),
                        prizeSnapshot = PrizeSnapshot(commands = listOf("say won")),
                    ),
                ),
            )
            storage.addPendingSnapshot(playerId, "rare", "claimed", PrizeSnapshot(commands = listOf("say claimed")), "op-claimed")
            val row = storage.getPendingPrizes(playerId).single()
            val claimId = serverA.newClaimId()
            storage.takePendingPrizes(playerId, listOf(row.id), claimId, serverA.serverId)
            storage.startPendingClaim(playerId, claimId, row, ClaimPart.COMMAND)
            val receiptsBefore = storage.listRecentOpenOperations(10).sortedBy { it.operationId }
            val stepsBefore = listOf("op-charging", "op-selected").map(::steps)
            val later = Instant.now().plusSeconds(60)

            val otherServer = OpenRecovery(storage, FakeDispatcher()).recover(later, ServerIdentity("server-b"))

            assertEquals(RecoverySummary(refunded = 0, keptPending = 0, unknown = 0, claimsReleased = 0), otherServer)
            assertEquals(receiptsBefore, storage.listRecentOpenOperations(10).sortedBy { it.operationId })
            assertEquals(stepsBefore, listOf("op-charging", "op-selected").map(::steps))
            assertEquals(emptyList<String>(), steps("op-claimed"))
            assertEquals(0, storage.getVirtualKeys(playerId, "rare"))
            assertEquals(emptyList<PendingPrize>(), storage.getPendingPrizes(playerId))
            assertEquals(emptyList<RecoveredClaim>(), storage.listUnknownClaims(10))
            assertEquals(emptyList<OpenOperation>(), storage.listUnknownOpenOperations(10))
            assertEquals(emptyList<RecoveredClaim>(), storage.listUnknownClaims(10, staleBefore = Instant.EPOCH))
            val held = storage.listUnknownClaims(10, staleBefore = later).single()
            assertEquals(Triple("claimed", false, serverA.serverId), Triple(held.prize.prizeId, held.unknown, held.heldBy))
            assertEquals(
                setOf("op-charging", "op-selected"),
                storage.listUnknownOpenOperations(10, staleBefore = later).map { it.operationId }.toSet(),
            )

            val sameServer = OpenRecovery(storage, FakeDispatcher()).recover(later, ServerIdentity(TEST_SERVER_ID))

            assertEquals(RecoverySummary(refunded = 0, keptPending = 1, unknown = 2, claimsReleased = 0), sameServer)
            val receipts = storage.listRecentOpenOperations(10).associateBy { it.operationId }
            assertEquals(OpenOperationState.UNKNOWN, receipts.getValue("op-charging").state)
            assertEquals(OpenOperationState.RECOVERABLE, receipts.getValue("op-selected").state)
            assertEquals(2, storage.getVirtualKeys(playerId, "rare"))
            assertEquals(listOf("say won"), storage.getPendingPrizes(playerId).map { it.snapshot?.commands.orEmpty().single() })
            assertEquals(listOf("claimed"), storage.listUnknownClaims(10).map { it.prize.prizeId })
        }
    }

    @Test
    fun `startup recovery leaves an opening whose recovery moves money unfinished while no economy is registered`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-charged", "req-1", playerId, "rare"), debitVirtualKeys = false)
            storage.updateOpenReceipt("op-charged", OpenReceiptUpdate(amountCharged = BigDecimal("10")))
            storage.recordOpenOperation(receiptCreate("op-grant", "req-2", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-grant",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "prize selected",
                    prizeId = "won",
                    update = OpenReceiptUpdate(
                        deliverySteps = listOf(DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.PLANNED, "7")),
                        prizeSnapshot = PrizeSnapshot(),
                    ),
                ),
            )
            storage.recordOpenOperation(receiptCreate("op-free", "req-3", playerId, "rare"), debitVirtualKeys = false)

            val summary = OpenRecovery(storage, FakeDispatcher()).recover(Instant.now().plusSeconds(60), ServerIdentity(TEST_SERVER_ID))

            assertEquals(RecoverySummary(refunded = 1, keptPending = 0, unknown = 0, claimsReleased = 0), summary)
            assertEquals(
                mapOf(
                    "op-charged" to OpenOperationState.KEY_CONSUMED,
                    "op-grant" to OpenOperationState.PRIZE_SELECTED,
                    "op-free" to OpenOperationState.FAILED,
                ),
                storage.listRecentOpenOperations(10).associate { it.operationId to it.state },
            )
            assertEquals(1, storage.getVirtualKeys(playerId, "rare"))
        }
    }

    @Test
    fun `receipts are listed newest first by player, crate, state and time, a page at a time, with the keys they kept`() = runTest {
        val alex = UUID.randomUUID()
        val other = UUID.randomUUID()
        val clock = SteppedClock(Instant.parse("2026-12-01T10:00:00Z"))
        withStorage(clock) { storage ->
            suspend fun open(id: String, uuid: UUID, crate: String, keys: Int, at: String) {
                clock.now = Instant.parse(at)
                val name = if (uuid == alex) "Alex" else "Sam"
                storage.recordOpenOperation(
                    receiptCreate(id, "req-$id", uuid, crate, keysDebited = keys, playerName = name),
                    debitVirtualKeys = false,
                )
            }
            open("op-1", alex, "rare", 1, "2026-12-01T10:00:00Z")
            open("op-2", alex, "rare", 2, "2026-12-02T10:00:00Z")
            open("op-3", alex, "epic", 3, "2026-12-03T10:00:00Z")
            open("op-4", other, "rare", 4, "2026-12-04T10:00:00Z")
            open("op-5", alex, "rare", 5, "2026-12-05T10:00:00Z")
            storage.advanceOpenOperation("op-5", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.FAILED, "refunded"))
            storage.advanceOpenOperation("op-2", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.DELIVERED, "delivered"))

            val all = storage.listReceipts(ReceiptFilter(), 0, 10)
            val byPlayer = storage.listReceipts(ReceiptFilter(uuid = alex), 0, 10)
            val byName = storage.listReceipts(ReceiptFilter(playerName = "aLeX"), 0, 10)
            val byCrate = storage.listReceipts(ReceiptFilter(uuid = alex, crateId = "rare"), 0, 10)
            val byState = storage.listReceipts(ReceiptFilter(states = setOf(OpenOperationState.DELIVERED, OpenOperationState.FAILED)), 0, 10)
            val byTime = storage.listReceipts(
                ReceiptFilter(createdFrom = Instant.parse("2026-12-02T10:00:00Z"), createdBefore = Instant.parse("2026-12-04T10:00:00Z")),
                0,
                10,
            )
            val secondPage = storage.listReceipts(ReceiptFilter(), 2, 2)
            val none = storage.listReceipts(ReceiptFilter(crateId = "missing"), 0, 10)

            assertEquals(listOf("op-5", "op-4", "op-3", "op-2", "op-1"), all.receipts.map { it.operationId })
            assertEquals(5, all.total)
            assertEquals(10L, all.keysKept)
            assertEquals(Instant.parse("2026-12-05T10:00:00Z"), all.receipts.first().createdAt)
            assertEquals(listOf("op-5", "op-3", "op-2", "op-1"), byPlayer.receipts.map { it.operationId })
            assertEquals(6L, byPlayer.keysKept)
            assertEquals(byPlayer.receipts.map { it.operationId }, byName.receipts.map { it.operationId })
            assertEquals(listOf("op-5", "op-2", "op-1"), byCrate.receipts.map { it.operationId })
            assertEquals(listOf("op-5", "op-2"), byState.receipts.map { it.operationId })
            assertEquals(2L, byState.keysKept)
            assertEquals(listOf("op-3", "op-2"), byTime.receipts.map { it.operationId })
            assertEquals(listOf("op-3", "op-2"), secondPage.receipts.map { it.operationId })
            assertEquals(5, secondPage.total)
            assertEquals(ReceiptPage(emptyList(), 0, 0L, 0L), none)
            assertEquals(0L, all.keysUnknown)

            clock.now = Instant.parse("2026-12-06T10:00:00Z")
            storage.recordOpenOperation(
                receiptCreate("op-6", "req-op-6", alex, "legendary", KeyType.Physical, OpenOperationState.CREATED, keysDebited = 6),
                debitVirtualKeys = false,
            )
            storage.recordOpenOperation(receiptCreate("op-7", "req-op-7", alex, "legendary", keysDebited = 7), debitVirtualKeys = false)
            storage.recordOpenOperation(receiptCreate("op-8", "req-op-8", alex, "legendary", keysDebited = 8), debitVirtualKeys = false)
            storage.advanceOpenOperation("op-7", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.UNKNOWN, "unknown"))
            val unsure = storage.listReceipts(ReceiptFilter(crateId = "legendary"), 0, 10)

            assertEquals(3, unsure.total)
            assertEquals(8L, unsure.keysKept)
            assertEquals(13L, unsure.keysUnknown)
        }
    }

    @Test
    fun `a receipt is found by its id or the start of it, with its history oldest first`() = runTest {
        val playerId = UUID.randomUUID()
        val clock = SteppedClock(Instant.parse("2026-12-01T10:00:00Z"))
        withStorage(clock) { storage ->
            storage.recordOpenOperation(receiptCreate("abc-1", "req-1", playerId, "rare"), debitVirtualKeys = false)
            clock.now = Instant.parse("2026-12-01T10:00:01Z")
            storage.recordOpenOperation(receiptCreate("abc-12", "req-2", playerId, "rare"), debitVirtualKeys = false)
            storage.recordOpenOperation(receiptCreate("a%c-3", "req-3", playerId, "rare"), debitVirtualKeys = false)
            clock.now = Instant.parse("2026-12-01T10:00:02Z")
            storage.advanceOpenOperation("abc-1", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.DELIVERED, "delivered"))

            assertEquals(listOf("abc-1"), storage.findReceipts("abc-1", 10).map { it.operationId })
            assertEquals(listOf("abc-12", "abc-1"), storage.findReceipts("abc", 10).map { it.operationId })
            assertEquals(listOf("abc-12"), storage.findReceipts("abc", 1).map { it.operationId })
            assertEquals(listOf("a%c-3"), storage.findReceipts("a%", 10).map { it.operationId })
            assertEquals(emptyList<OpenOperation>(), storage.findReceipts("a_c", 10))
            assertEquals(emptyList<OpenOperation>(), storage.findReceipts("", 10))
            assertEquals(
                listOf(
                    ReceiptStep(OpenOperationState.KEY_CONSUMED.name, "key consumed", Instant.parse("2026-12-01T10:00:00Z")),
                    ReceiptStep(OpenOperationState.DELIVERED.name, "delivered", Instant.parse("2026-12-01T10:00:02Z")),
                ),
                storage.listReceiptSteps("abc-1", 10),
            )
            assertEquals(1, storage.listReceiptSteps("abc-1", 1).size)
        }
    }

    @Test
    fun `slate audit answers a player who lost 10 keys from one command and shows each receipt in full`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "rare", 10)
            repeat(10) { index ->
                val id = "receipt-$index"
                storage.recordOpenOperation(receiptCreate(id, "req-$index", playerId, "rare"), debitVirtualKeys = true)
                storage.advanceOpenOperation(
                    id,
                    setOf(OpenOperationState.KEY_CONSUMED),
                    OpenTransition(
                        OpenOperationState.DELIVERED,
                        "delivered",
                        prizeId = "diamond",
                        update = OpenReceiptUpdate(
                            rollValue = 0.25,
                            rollSeed = 42L,
                            effectiveChance = 0.5,
                            deliverySteps = listOf(DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "diamond x1")),
                        ),
                    ),
                )
            }
            assertEquals(0, storage.getVirtualKeys(playerId, "rare"))
            val noPlayerByName: () -> Unit = {
                every { SlateAPI.storageService() } returns storage
                every { Bukkit.getPlayerExact(any()) } returns null
                every { Bukkit.getOfflinePlayerIfCached(any()) } returns null
            }

            val (sender, messages) = runSlateCommand("slate audit --player alex --crate rare", storage, noPlayerByName)

            verify {
                messages.send(
                    sender,
                    MessageKeys.AUDIT_LIST_HEADER,
                    mapOf<String, Any?>("first" to 1L, "last" to 10L, "total" to 10, "keys" to 10L, "unknown" to 0L),
                )
            }
            verify(exactly = 10) {
                messages.send(
                    sender,
                    MessageKeys.AUDIT_LIST_ROW,
                    match { it["player"] == "Alex" && it["keys"] == "1" && it["state"] == OpenOperationState.DELIVERED && it["prize"] == "diamond" },
                )
            }
            verify(exactly = 0) { messages.send(sender, MessageKeys.AUDIT_LIST_FOOTER, any()) }
            verify(exactly = 0) { messages.send(sender, MessageKeys.AUDIT_UNKNOWN_EMPTY, any()) }

            val (detailSender, detail) = runSlateCommand("slate audit receipt-3", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify { detail.send(detailSender, MessageKeys.AUDIT_DETAIL_HEADER, match { it["state"] == OpenOperationState.DELIVERED }) }
            verify { detail.send(detailSender, MessageKeys.AUDIT_DETAIL_COST, match { it["keys"] == "1" && it["charged"] == "0" }) }
            verify {
                detail.send(
                    detailSender,
                    MessageKeys.AUDIT_DETAIL_ROLL,
                    mapOf<String, Any?>("prize" to "diamond", "chance" to "50%", "roll" to "0.25", "seed" to "42", "selector" to "1"),
                )
            }
            verify { detail.send(detailSender, MessageKeys.AUDIT_DETAIL_HASH, any()) }
            verify {
                detail.send(
                    detailSender,
                    MessageKeys.AUDIT_DETAIL_STEP,
                    mapOf<String, Any?>("index" to 1, "type" to DeliveryStep.ITEM, "status" to DeliveryStepStatus.CONFIRMED, "detail" to "diamond x1"),
                )
            }
            verify { detail.send(detailSender, MessageKeys.AUDIT_DETAIL_HISTORY_HEADER, mapOf("count" to 2)) }
            verify { detail.send(detailSender, MessageKeys.AUDIT_DETAIL_HISTORY_ROW, match { it["message"] == "delivered" }) }
        }
    }

    @Test
    fun `slate audit with no query lists the first page of receipts and then the receipts to check by hand`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            repeat(12) { index ->
                storage.recordOpenOperation(receiptCreate("op-$index", "req-$index", playerId, "rare"), debitVirtualKeys = false)
            }
            storage.advanceOpenOperation("op-0", setOf(OpenOperationState.KEY_CONSUMED), OpenTransition(OpenOperationState.UNKNOWN, "unknown"))

            val (sender, messages) = runSlateCommand("slate audit", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify { messages.send(sender, MessageKeys.AUDIT_LIST_HEADER, mapOf<String, Any?>("first" to 1L, "last" to 10L, "total" to 12, "keys" to 11L, "unknown" to 1L)) }
            verify(exactly = 10) { messages.send(sender, MessageKeys.AUDIT_LIST_ROW, any()) }
            verify { messages.send(sender, MessageKeys.AUDIT_LIST_FOOTER, match { it["page"] == 1 && it["pages"] == 2 }) }
            verify { messages.send(sender, MessageKeys.AUDIT_UNKNOWN_HEADER, mapOf("count" to 1)) }
            verify(exactly = 1) { messages.send(sender, MessageKeys.AUDIT_UNKNOWN_ROW, match { it["state"] == OpenOperationState.UNKNOWN }) }

            val (pageSender, page) = runSlateCommand("slate audit --page 2", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify { page.send(pageSender, MessageKeys.AUDIT_LIST_HEADER, mapOf<String, Any?>("first" to 11L, "last" to 12L, "total" to 12, "keys" to 11L, "unknown" to 1L)) }
            verify(exactly = 2) { page.send(pageSender, MessageKeys.AUDIT_LIST_ROW, any()) }
            verify(exactly = 0) { page.send(pageSender, MessageKeys.AUDIT_UNKNOWN_HEADER, any()) }

            val (pinnedSender, pinned) = runSlateCommand("slate audit --until 2999-01-01", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify(exactly = 10) { pinned.send(pinnedSender, MessageKeys.AUDIT_LIST_ROW, any()) }
            verify { pinned.send(pinnedSender, MessageKeys.AUDIT_UNKNOWN_HEADER, mapOf("count" to 1)) }

            val (prefixSender, prefix) = runSlateCommand("slate audit op-", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify { prefix.send(prefixSender, MessageKeys.AUDIT_AMBIGUOUS_MORE, mapOf<String, Any?>("id" to "op-", "count" to 10)) }
            verify(exactly = 10) { prefix.send(prefixSender, MessageKeys.AUDIT_LIST_ROW, any()) }
        }
    }

    @Test
    fun `the open history lists an opening once its delivery ended and max pulls count it from its selection`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            storage.logOpen(playerId, "rare", "older", "Older", KeyType.Virtual)
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "rare"), debitVirtualKeys = false)
            storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "prize selected",
                    prizeId = "won",
                    openLog = OpenLogEntry("won", "Won", KeyType.Virtual),
                ),
            )
            suspend fun listed() = listOf(
                storage.listOpenHistory(playerId, 10).map { it.prizeId },
                listOfNotNull(storage.getLatestOpen("rare")?.prizeId),
                listOfNotNull(storage.getLatestOpen(playerId, "rare")?.prizeId),
                storage.listRecentWinners("rare", 10).map { it.prizeId },
            )

            val whileDelivering = listed()
            val countedWhileDelivering = storage.countOpens(playerId, "rare")
            storage.advanceOpenOperation(
                "op-1",
                setOf(OpenOperationState.PRIZE_SELECTED),
                OpenTransition(OpenOperationState.RECOVERABLE, "kept pending"),
            )
            val delivered = listed()

            assertEquals(List(4) { listOf("older") }, whileDelivering)
            assertEquals(2, countedWhileDelivering)
            assertEquals(2, storage.countTotalOpens(playerId))
            assertEquals(2, storage.countTotalOpens("rare"))
            assertEquals(listOf(listOf("won", "older"), listOf("won"), listOf("won"), listOf("won", "older")), delivered)
        }
    }

    @Test
    fun `a receipt write whose commit fails is read back on SQLite and left to startup recovery on a database server`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { }
        val faulty = database.faultyDataSource()
        val storage = TaffyStorage(
            storagePlugin(dataPath),
            ErrorReports(),
            database.settings,
            open = { plugin, errors, _, clock ->
                java.util.concurrent.CompletableFuture.completedFuture(Storage.over(plugin, errors, database.dialect, faulty, "", clock))
            },
        )
        try {
            storage.initialize()
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "rare", keysDebited = 2), debitVirtualKeys = false)
            val refund = OpenTransition(OpenOperationState.FAILED, "key refunded", creditVirtualKeys = 2)

            faulty.faults().failCommit(1, false, false)
            val notWritten = runCatching { storage.advanceOpenOperation("op-1", setOf(OpenOperationState.KEY_CONSUMED), refund) }
                .exceptionOrNull()
            faulty.faults().failCommit(1, true, false)
            val written = runCatching { storage.advanceOpenOperation("op-1", setOf(OpenOperationState.KEY_CONSUMED), refund) }

            if (database.dialect == Dialect.SQLITE) {
                assertTrue(notWritten is IllegalStateException && notWritten !is OpenOperationMovedException) {
                    notWritten?.stackTraceToString().orEmpty()
                }
                assertEquals(OpenOperationState.FAILED, written.getOrThrow().state)
            } else {
                assertTrue(notWritten is OpenOperationUnknownException) { notWritten?.stackTraceToString().orEmpty() }
                assertTrue(written.exceptionOrNull() is OpenOperationUnknownException) { written.toString() }
            }
            assertEquals(OpenOperationState.FAILED, storage.findOpenOperationByRequest("req-1", playerId, "rare")!!.state)
            assertEquals(2, storage.getVirtualKeys(playerId, "rare"))
        } finally {
            storage.shutdown()
        }
    }

    @Test
    fun `a read back that fails leaves the receipt write unknown`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { }
        val faulty = database.faultyDataSource()
        val storage = TaffyStorage(
            storagePlugin(dataPath),
            ErrorReports(),
            database.settings,
            readsBackUnknownCommits = true,
            open = { plugin, errors, _, clock ->
                java.util.concurrent.CompletableFuture.completedFuture(Storage.over(plugin, errors, database.dialect, faulty, "", clock))
            },
        )
        try {
            storage.initialize()
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "rare"), debitVirtualKeys = false)

            faulty.faults().failCommit(1, true, true)
            val failure = runCatching {
                storage.advanceOpenOperation(
                    "op-1",
                    setOf(OpenOperationState.KEY_CONSUMED),
                    OpenTransition(OpenOperationState.FAILED, "key refunded", creditVirtualKeys = 1),
                )
            }.exceptionOrNull()

            assertTrue(failure is OpenOperationUnknownException) { failure?.stackTraceToString().orEmpty() }
            assertEquals(1, storage.getVirtualKeys(playerId, "rare"))
        } finally {
            storage.shutdown()
        }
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
    fun `removeCrateAnchors removes the anchors of one crate in the given worlds and keeps those in other worlds`() = runTest {
        withStorage { storage ->
            val worlds = setOf("minecraft:world", "minecraft:the_nether")
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:world", x = 1, y = 2, z = 3)
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:the_nether", x = -4, y = 70, z = 9)
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:vote", x = 11, y = 64, z = 12)
            storage.upsertCrateAnchor(crateId = "alpha", worldKey = "minecraft:World", x = 13, y = 64, z = 14)
            storage.upsertCrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 5, y = 6, z = 7)
            storage.upsertCrateAnchor(crateId = "Alpha", worldKey = "minecraft:world", x = 8, y = 9, z = 10)
            val inOtherWorlds = setOf(
                CrateAnchor(crateId = "alpha", worldKey = "minecraft:vote", x = 11, y = 64, z = 12),
                CrateAnchor(crateId = "alpha", worldKey = "minecraft:World", x = 13, y = 64, z = 14),
            )

            val removal = storage.removeCrateAnchors("alpha", worlds)

            assertEquals(
                setOf(
                    CrateAnchor(crateId = "alpha", worldKey = "minecraft:world", x = 1, y = 2, z = 3),
                    CrateAnchor(crateId = "alpha", worldKey = "minecraft:the_nether", x = -4, y = 70, z = 9),
                ),
                removal.removed.toSet(),
            )
            assertEquals(2, removal.removed.size)
            assertEquals(inOtherWorlds, removal.kept.toSet())
            assertEquals(2, removal.kept.size)
            assertEquals(
                inOtherWorlds + setOf(
                    CrateAnchor(crateId = "beta", worldKey = "minecraft:world", x = 5, y = 6, z = 7),
                    CrateAnchor(crateId = "Alpha", worldKey = "minecraft:world", x = 8, y = 9, z = 10),
                ),
                storage.listCrateAnchors().toSet(),
            )
            assertEquals(CrateAnchorRemoval(emptyList(), removal.kept), storage.removeCrateAnchors("alpha", worlds))
            assertEquals(CrateAnchorRemoval(emptyList(), emptyList()), storage.removeCrateAnchors("missing", worlds))
            assertEquals(4, storage.listCrateAnchors().size)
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
    fun `the reads behind placeholders race openings, never see a value go back, and every opening lands`() = runTest {
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        withStorage { storage ->
            val pity = StorageBackedPityTracker(storage)
            storage.setVirtualKeys(playerId, crateId, RACE_CONTENDERS)

            val readers = RaceRunner.race(RACE_CONTENDERS * 2) { index ->
                runBlocking {
                    if (index % 2 == 0) {
                        val opening = index / 2
                        val receipt = receiptCreate("op-$opening", "req-$opening", playerId, crateId)
                        assertNotNull(storage.recordOpenOperation(receipt, debitVirtualKeys = true))
                        pity.increment(playerId, crateId)
                        storage.logOpen(playerId, crateId, "gem", "Gem", KeyType.Virtual)
                        null
                    } else {
                        List(PLACEHOLDER_READS) {
                            PlaceholderValues(
                                keys = storage.getVirtualKeys(playerId, crateId),
                                pity = storage.getPityCount(playerId, crateId),
                                opens = storage.countOpens(playerId, crateId),
                                pending = storage.getPendingPrizes(playerId).size,
                                receipts = storage.listRecentOpenOperations(1).size,
                            )
                        }
                    }
                }
            }.filterNotNull()

            readers.forEach { values ->
                values.forEach { assertTrue(it.within(RACE_CONTENDERS)) { values.toString() } }
                values.zipWithNext().forEach { (earlier, later) ->
                    assertTrue(later.keys <= earlier.keys && later.pity >= earlier.pity && later.opens >= earlier.opens) {
                        values.toString()
                    }
                }
            }
            assertEquals(0, storage.getVirtualKeys(playerId, crateId))
            assertEquals(RACE_CONTENDERS, storage.getPityCount(playerId, crateId))
            assertEquals(RACE_CONTENDERS, storage.countOpens(playerId, crateId))
            assertEquals(RACE_CONTENDERS, storage.listRecentOpenOperations(RACE_CONTENDERS * 2).size)
        }
    }

    @Test
    fun `a key delivery is recorded once per transaction id, player and crate and credits its virtual keys with it`() = runTest {
        val buyer = UUID.randomUUID()
        val other = UUID.randomUUID()
        withStorage { storage ->
            storage.setVirtualKeys(buyer, "alpha", 2)

            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-1", buyer, "alpha", 3, KeyType.Virtual), creditVirtualKeys = true))
            assertFalse(storage.recordKeyDelivery(KeyDelivery("tbx-1", buyer, "alpha", 3, KeyType.Virtual), creditVirtualKeys = true))
            assertFalse(storage.recordKeyDelivery(KeyDelivery("tbx-1", buyer, "alpha", 9, KeyType.Physical), creditVirtualKeys = false))
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-1", buyer, "beta", 5, KeyType.Virtual), creditVirtualKeys = true))
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-1", other, "alpha", 1, KeyType.Virtual), creditVirtualKeys = true))
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-2", buyer, "alpha", 4, KeyType.Virtual), creditVirtualKeys = true))
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-3", buyer, "alpha", 6, KeyType.Physical), creditVirtualKeys = false))

            assertEquals(2 + 3 + 4, storage.getVirtualKeys(buyer, "alpha"))
            assertEquals(5, storage.getVirtualKeys(buyer, "beta"))
            assertEquals(1, storage.getVirtualKeys(other, "alpha"))

            assertTrue(storage.removeKeyDelivery("tbx-3", buyer, "alpha"))
            assertFalse(storage.removeKeyDelivery("tbx-3", buyer, "alpha"))
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-3", buyer, "alpha", 6, KeyType.Physical), creditVirtualKeys = false))
            assertEquals(9, storage.getVirtualKeys(buyer, "alpha"))
        }
    }

    @Test
    fun `the gives of a store cart run in one tick and run again each credit once`() = runTest {
        val buyer = UUID.randomUUID()
        val cart = listOf(
            KeyDelivery("cart-1", buyer, "cosmetic", 1, KeyType.Virtual),
            KeyDelivery("cart-1", buyer, "pet", 5, KeyType.Virtual),
            KeyDelivery("cart-2", buyer, "pet", 2, KeyType.Virtual),
            KeyDelivery("cart-2", buyer, "rare", 3, KeyType.Virtual),
        )
        withStorage { storage ->
            val recorded = RaceRunner.race(RACE_CONTENDERS) { index ->
                val delivery = cart[index % cart.size]
                delivery to runBlocking { storage.recordKeyDelivery(delivery, creditVirtualKeys = true) }
            }

            cart.forEach { delivery ->
                assertEquals(1, recorded.count { (given, credited) -> given == delivery && credited }) { delivery.toString() }
            }
            assertEquals(1, storage.getVirtualKeys(buyer, "cosmetic"))
            assertEquals(5 + 2, storage.getVirtualKeys(buyer, "pet"))
            assertEquals(3, storage.getVirtualKeys(buyer, "rare"))
        }
    }

    @Test
    fun `store deliveries are recorded and queued in one transaction, held by the give or by no delivery, once each`() = runTest {
        val buyer = UUID.randomUUID()
        val other = UUID.randomUUID()
        withStorage { storage ->
            val held = KeyDelivery("tbx-h", buyer, "alpha", 2, KeyType.Physical)
            val waiting = KeyDelivery("tbx-h", other, "alpha", 3, KeyType.Physical)
            val waitingRecord = KeyGiveRecord(
                other, "Other", "alpha", KeyType.Physical, 3, KeyGiveSource.STORE, "tbx-h", queued = 3, serverId = "server-a",
            )
            val queued = listOf(
                QueuedDelivery(held, QueuedKeyGive(buyer, "Buyer", "alpha", 2, silent = false, transactionId = "tbx-h"), held = true),
                QueuedDelivery(
                    waiting,
                    QueuedKeyGive(other, "Other", "alpha", 3, silent = true, transactionId = "tbx-h"),
                    held = false,
                    record = waitingRecord,
                ),
            )

            val stored = RaceRunner.race(RACE_CONTENDERS) { index ->
                runBlocking { storage.queueKeyDeliveries(queued, "server-$index:run:1", "server-$index") }
            }.flatten().associateBy { it.uuid }

            assertEquals(setOf(buyer, other), stored.keys)
            val heldRow = stored.getValue(buyer)
            val waitingRow = stored.getValue(other)
            assertEquals(Triple(2, false, "tbx-h"), Triple(heldRow.amount, heldRow.silent, heldRow.transactionId))
            assertTrue(heldRow.heldBy!!.startsWith("server-"))
            assertNull(waitingRow.heldBy)
            assertFalse(storage.recordKeyDelivery(held, creditVirtualKeys = false))
            assertFalse(storage.recordKeyDelivery(waiting, creditVirtualKeys = false))
            assertFalse(storage.hasQueuedKeyGives(buyer))
            assertEquals(listOf(waitingRow.id), storage.takeQueuedKeyGives(other, "server-x:run:1", "server-x").map { it.id })
            assertEquals(
                listOf(waitingRecord),
                storage.listKeyGives(ReceiptFilter(uuid = other), 0, 10).gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
            )
            assertEquals(0, storage.listKeyGives(ReceiptFilter(uuid = buyer), 0, 10).total)

            val claim = "${heldRow.heldBy}:run:1"
            val settled = waitingRecord.copy(uuid = buyer, playerName = "Buyer", amount = 2, queued = 0, placed = 1, virtual = 1)
            assertTrue(storage.settleQueuedKeyGive(heldRow.id, claim, 1, settled))
            assertEquals(1, storage.getVirtualKeys(buyer, "alpha"))
            assertEquals(1, storage.listKeyGives(ReceiptFilter(uuid = buyer), 0, 10).total)
        }
    }

    @Test
    fun `a held store delivery that gave nothing is removed with its record or given back to the queue with its record`() = runTest {
        val buyer = UUID.randomUUID()
        withStorage { storage ->
            val delivery = KeyDelivery("tbx-c", buyer, "alpha", 2, KeyType.Physical)
            val queued = listOf(
                QueuedDelivery(delivery, QueuedKeyGive(buyer, "Buyer", "alpha", 2, silent = false, transactionId = "tbx-c"), held = true),
            )
            val first = storage.queueKeyDeliveries(queued, "server-a:run:1", "server-a").single()

            assertFalse(storage.cancelKeyDelivery(first.id, "server-b:run:1", delivery))
            assertTrue(storage.cancelKeyDelivery(first.id, "server-a:run:1", delivery))
            assertFalse(storage.cancelKeyDelivery(first.id, "server-a:run:1", delivery))
            assertFalse(storage.hasQueuedKeyGives(buyer))

            val again = storage.queueKeyDeliveries(queued, "server-a:run:2", "server-a").single()
            val record = KeyGiveRecord(buyer, "Buyer", "alpha", KeyType.Physical, 2, KeyGiveSource.STORE, "tbx-c", queued = 2)
            assertFalse(storage.releaseQueuedKeyGive(again.id, "server-a:run:1", record))
            assertTrue(storage.releaseQueuedKeyGive(again.id, "server-a:run:2", record))

            assertTrue(storage.hasQueuedKeyGives(buyer))
            assertEquals(listOf(record), storage.listKeyGives(ReceiptFilter(uuid = buyer), 0, 10).gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) })
            assertEquals(emptyList<QueuedKeyGive>(), storage.queueKeyDeliveries(queued, "server-a:run:3", "server-a"))
        }
    }

    @Test
    fun `a key give stored under a source this version does not know is listed under its stored name`() = runTest {
        val buyer = UUID.randomUUID()
        withStorage { storage ->
            storage.recordKeyGive(
                KeyGiveRecord(buyer, "Buyer", "alpha", KeyType.Virtual, 1, KeyGiveSource.UNKNOWN, serverId = "server-b", storedSource = "raffle"),
            )

            val listed = storage.listKeyGives(ReceiptFilter(uuid = buyer), 0, 10).gives.single()

            assertEquals(KeyGiveSource.UNKNOWN to "raffle", listed.source to listed.sourceName)
        }
    }

    @Test
    fun `a store give run twice with one transaction id credits once, also to a player who never joined`() = runTest {
        val neverJoined = UUID.randomUUID()
        withStorage { storage ->
            val command = "slate key give $neverJoined alpha 3 --virtual --transaction tbx-77 --reason store"
            val replies = (1..2).map { runSlateCommand(command, storage) { withKeyCommandServices(storage) } }

            assertEquals(3, storage.getVirtualKeys(neverJoined, "alpha"))
            verify(exactly = 1) {
                replies[0].second.send(replies[0].first, MessageKeys.KEYS_GIVE_SUCCESS, match { it["message"].toString().contains("3 virtual") })
            }
            verify(exactly = 1) {
                replies[1].second.send(replies[1].first, MessageKeys.KEYS_GIVE_REPEATED, match { it["transaction"] == "tbx-77" })
            }
            assertEquals(
                listOf(KeyGiveRecord(neverJoined, null, "alpha", KeyType.Virtual, 3, KeyGiveSource.STORE, "tbx-77", virtual = 3, serverId = "server-a")),
                storage.listKeyGives(ReceiptFilter(uuid = neverJoined), 0, 10).gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
            )
            assertTrue(storage.recordKeyDelivery(KeyDelivery("tbx-77", neverJoined, "beta", 1, KeyType.Virtual), true))
        }
    }

    @Test
    fun `a batch of key deliveries records each once in one transaction and credits only those it recorded`() = runTest {
        val players = List(GIVE_ALL_PLAYERS) { UUID.randomUUID() }
        val deliveries = players.map { KeyDelivery("tbx-all", it, "alpha", 2, KeyType.Virtual) }
        withStorage { storage ->
            storage.setVirtualKeys(players[0], "alpha", 5)
            assertTrue(storage.recordKeyDelivery(deliveries[1], creditVirtualKeys = true))

            val recorded = storage.recordKeyDeliveries(deliveries, creditVirtualKeys = true)

            assertEquals(deliveries.toSet() - deliveries[1], recorded.toSet())
            assertEquals(5 + 2, storage.getVirtualKeys(players[0], "alpha"))
            players.drop(1).forEach { assertEquals(2, storage.getVirtualKeys(it, "alpha")) }

            assertEquals(emptyList<KeyDelivery>(), storage.recordKeyDeliveries(deliveries, creditVirtualKeys = true))
            assertEquals(5 + 2, storage.getVirtualKeys(players[0], "alpha"))
            players.drop(1).forEach { assertEquals(2, storage.getVirtualKeys(it, "alpha")) }

            val physical = players.map { KeyDelivery("tbx-physical", it, "alpha", 4, KeyType.Physical) }
            assertEquals(physical.toSet(), storage.recordKeyDeliveries(physical, creditVirtualKeys = false).toSet())
            assertEquals(2, storage.getVirtualKeys(players[1], "alpha"))
            assertFalse(storage.recordKeyDelivery(physical[3], creditVirtualKeys = false))
        }
    }

    @Test
    fun `a batched virtual key give adds to every balance and keeps each at most the largest int`() = runTest {
        val players = List(GIVE_ALL_PLAYERS) { UUID.randomUUID() }
        withStorage { storage ->
            storage.setVirtualKeys(players[0], "alpha", Int.MAX_VALUE - 1)
            storage.setVirtualKeys(players[1], "alpha", 7)

            storage.addVirtualKeysToEach(players, "alpha", 3)
            storage.addVirtualKeysToEach(emptyList(), "alpha", 3)
            storage.addVirtualKeysToEach(players, "alpha", 0)

            assertEquals(Int.MAX_VALUE, storage.getVirtualKeys(players[0], "alpha"))
            assertEquals(10, storage.getVirtualKeys(players[1], "alpha"))
            players.drop(2).forEach { assertEquals(3, storage.getVirtualKeys(it, "alpha")) }
        }
    }

    @Test
    fun `concurrent give-alls of one transaction from several servers credit each player once`() = runTest {
        val players = List(GIVE_ALL_PLAYERS) { UUID.randomUUID() }
        val deliveries = players.map { KeyDelivery("tbx-race", it, "alpha", 1, KeyType.Virtual) }
        withStorage { storage ->
            val recorded = RaceRunner.race(GIVE_ALL_SERVERS) { index ->
                runBlocking { storage.recordKeyDeliveries(deliveries.shuffled(kotlin.random.Random(index)), creditVirtualKeys = true) }
            }

            assertEquals(deliveries.sortedBy { it.uuid.toString() }, recorded.flatten().sortedBy { it.uuid.toString() })
            players.forEach { assertEquals(1, storage.getVirtualKeys(it, "alpha")) }
        }
    }

    @Test
    fun `give-all credits every online player, and a repeat with the same transaction id credits nobody twice`() = runTest {
        val players = List(GIVE_ALL_PLAYERS) { index ->
            val id = UUID.randomUUID()
            mockk<Player> {
                every { uniqueId } returns id
                every { name } returns "Player$index"
            }
        }
        withStorage { storage ->
            val command = "slate key give-all alpha 2 --transaction tbx-all --reason event"
            val replies = (1..2).map {
                runSlateCommand(command, storage) {
                    withKeyCommandServices(storage)
                    every { Bukkit.getOnlinePlayers() } returns players.toMutableList()
                }
            }
            val untracked = runSlateCommand("slate key give-all alpha 1", storage) {
                withKeyCommandServices(storage)
                every { Bukkit.getOnlinePlayers() } returns players.take(3).toMutableList()
            }

            players.take(3).forEach { assertEquals(2 + 1, storage.getVirtualKeys(it.uniqueId, "alpha")) }
            players.drop(3).forEach { assertEquals(2, storage.getVirtualKeys(it.uniqueId, "alpha")) }
            verify(exactly = 1) {
                replies[0].second.send(
                    replies[0].first,
                    MessageKeys.KEYS_GIVE_ALL_RESULT,
                    match { it["players"] == GIVE_ALL_PLAYERS && it["given"] == GIVE_ALL_PLAYERS && it["repeated"] == 0 },
                )
            }
            verify(exactly = 1) {
                replies[1].second.send(
                    replies[1].first,
                    MessageKeys.KEYS_GIVE_ALL_RESULT,
                    match { it["given"] == 0 && it["repeated"] == GIVE_ALL_PLAYERS && it["failed"] == 0 },
                )
            }
            verify(exactly = 1) {
                untracked.second.send(untracked.first, MessageKeys.KEYS_GIVE_ALL_RESULT, match { it["given"] == 3 })
            }
        }
    }

    @Test
    fun `give-all with nobody online gives nothing and says so`() = runTest {
        withStorage { storage ->
            val (sender, messages) = runSlateCommand("slate key give-all alpha 2", storage) {
                withKeyCommandServices(storage)
                every { Bukkit.getOnlinePlayers() } returns mutableListOf()
            }

            verify(exactly = 1) { messages.send(sender, MessageKeys.KEYS_GIVE_ALL_NOBODY, any()) }
        }
    }

    @Test
    fun `a queued key give is taken by one delivery, given back, and removed with its overflow credited in one step`() = runTest {
        val playerId = UUID.randomUUID()
        val other = UUID.randomUUID()
        withStorage { storage ->
            assertFalse(storage.hasQueuedKeyGives(playerId))
            assertTrue(storage.queueKeyGive(QueuedKeyGive(playerId, "Buyer", "alpha", 2, silent = false)))
            assertTrue(storage.queueKeyGive(QueuedKeyGive(playerId, "Buyer", "beta", 3, silent = true, transactionId = "tbx-q")))
            assertTrue(storage.queueKeyGive(QueuedKeyGive(other, "Other", "alpha", 1, silent = false)))
            assertTrue(storage.hasQueuedKeyGives(playerId))

            val taken = storage.takeQueuedKeyGives(playerId, "server-a:run:1", "server-a")
            assertEquals(listOf("alpha" to 2, "beta" to 3), taken.map { it.crateId to it.amount })
            assertEquals(listOf(false, true), taken.map { it.silent })
            assertEquals(listOf(null, "tbx-q"), taken.map { it.transactionId })
            assertFalse(storage.hasQueuedKeyGives(playerId))
            assertEquals(emptyList<QueuedKeyGive>(), storage.takeQueuedKeyGives(playerId, "server-b:run:1", "server-b"))

            val (alpha, beta) = taken
            assertFalse(storage.releaseQueuedKeyGive(beta.id, "server-b:run:1"))
            assertTrue(storage.releaseQueuedKeyGive(beta.id, "server-a:run:1"))
            assertTrue(storage.hasQueuedKeyGives(playerId))
            assertEquals(listOf(beta.id), storage.takeQueuedKeyGives(playerId, "server-b:run:1", "server-b").map { it.id })

            storage.setVirtualKeys(playerId, "alpha", 4)
            assertFalse(storage.settleQueuedKeyGive(alpha.id, "server-b:run:1", 2))
            assertTrue(storage.settleQueuedKeyGive(alpha.id, "server-a:run:1", 2))
            assertFalse(storage.settleQueuedKeyGive(alpha.id, "server-a:run:1", 2))
            assertEquals(6, storage.getVirtualKeys(playerId, "alpha"))

            val held = storage.listHeldKeyGives(10, Instant.now().plusSeconds(60)).single()
            assertEquals(beta.id to "server-b", held.id to held.heldBy)
            assertNotNull(held.heldSince)
            assertEquals(emptyList<QueuedKeyGive>(), storage.listHeldKeyGives(10, Instant.EPOCH))
            assertTrue(storage.settleQueuedKeyGive(beta.id, "server-b:run:1", 0))
            assertEquals(0, storage.getVirtualKeys(playerId, "beta"))
            assertEquals(emptyList<QueuedKeyGive>(), storage.listHeldKeyGives(10, Instant.now().plusSeconds(60)))
            assertEquals(listOf(1), storage.takeQueuedKeyGives(other, "server-a:run:2", "server-a").map { it.amount })
        }
    }

    @Test
    fun `a queued key give with a store transaction is queued once, and the deliveries of several servers take it once`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val delivery = KeyDelivery("tbx-queue", playerId, "alpha", 2, KeyType.Physical)
            val give = QueuedKeyGive(playerId, "Buyer", "alpha", 2, silent = false, transactionId = "tbx-queue")

            val queued = RaceRunner.race(RACE_CONTENDERS) { runBlocking { storage.queueKeyGive(give, delivery) } }
            assertEquals(1, queued.count { it })
            assertFalse(storage.recordKeyDelivery(delivery, creditVirtualKeys = false))

            val taken = RaceRunner.race(RACE_CONTENDERS) { index ->
                runBlocking { storage.takeQueuedKeyGives(playerId, "server-$index:run:1", "server-$index") }
            }
            assertEquals(listOf(2), taken.flatten().map { it.amount })
        }
    }

    @Test
    fun `each key give is written in the transaction of its keys and listed by player, crate and time, newest first`() = runTest {
        val buyer = UUID.randomUUID()
        val other = UUID.randomUUID()
        val clock = SteppedClock(Instant.parse("2026-12-01T10:00:00Z"))
        withStorage(clock) { storage ->
            val base = KeyGiveRecord(buyer, "Buyer", "alpha", KeyType.Virtual, 3, KeyGiveSource.COMMAND, serverId = "server-a")

            storage.recordKeyGive(base.copy(virtual = 3))
            clock.now = clock.now.plusSeconds(60)
            val store = KeyDelivery("tbx-1", buyer, "alpha", 2, KeyType.Virtual)
            val storeGive = base.copy(amount = 2, source = KeyGiveSource.STORE, transactionId = "tbx-1", virtual = 2)
            assertTrue(storage.recordKeyDelivery(store, creditVirtualKeys = true, give = storeGive))
            assertFalse(storage.recordKeyDelivery(store, creditVirtualKeys = true, give = storeGive))
            clock.now = clock.now.plusSeconds(60)
            val dropped = base.copy(
                crateId = "beta",
                keyType = KeyType.Physical,
                amount = 5,
                placed = 1,
                dropped = 4,
                droppedAt = KeyDropLocation("world_nether", -12, 40, 300),
            )
            storage.recordKeyGive(dropped)
            clock.now = clock.now.plusSeconds(60)
            val queued = QueuedKeyGive(buyer, "Buyer", "alpha", 6, silent = false, transactionId = "tbx-2")
            val queuedGive = base.copy(keyType = KeyType.Physical, amount = 6, source = KeyGiveSource.STORE, transactionId = "tbx-2", queued = 6)
            val queuedDelivery = KeyDelivery("tbx-2", buyer, "alpha", 6, KeyType.Physical)
            assertTrue(storage.queueKeyGive(queued, queuedDelivery, queuedGive))
            assertFalse(storage.queueKeyGive(queued, queuedDelivery, queuedGive))
            clock.now = clock.now.plusSeconds(60)
            val held = storage.takeQueuedKeyGives(buyer, "server-a:run:1", "server-a").single()
            val settledGive = queuedGive.copy(source = KeyGiveSource.OFFLINE_DELIVERY, queued = 0, placed = 4, virtual = 2)
            assertFalse(storage.settleQueuedKeyGive(held.id, "server-b:run:1", 2, settledGive))
            assertTrue(storage.settleQueuedKeyGive(held.id, "server-a:run:1", 2, settledGive))
            clock.now = clock.now.plusSeconds(60)
            val allGive = KeyGiveRecord(other, null, "alpha", KeyType.Virtual, 1, KeyGiveSource.GIVE_ALL, virtual = 1)
            storage.addVirtualKeysToEach(listOf(other), "alpha", 1, listOf(allGive))
            val batch = listOf(KeyDelivery("tbx-3", buyer, "alpha", 1, KeyType.Virtual), KeyDelivery("tbx-3", other, "alpha", 1, KeyType.Virtual))
            assertTrue(storage.recordKeyDelivery(batch[0], creditVirtualKeys = true))
            val batchGives = batch.map { allGive.copy(uuid = it.uuid, transactionId = "tbx-3") }
            assertEquals(listOf(batch[1]), storage.recordKeyDeliveries(batch, creditVirtualKeys = true, gives = batchGives))

            assertEquals(3 + 2 + 2 + 1, storage.getVirtualKeys(buyer, "alpha"))
            assertEquals(0, storage.getVirtualKeys(buyer, "beta"))
            assertEquals(1 + 1, storage.getVirtualKeys(other, "alpha"))

            val all = storage.listKeyGives(ReceiptFilter(uuid = buyer), 0, 10)
            assertEquals(5, all.total)
            assertEquals(
                listOf(settledGive, queuedGive, dropped, storeGive, base.copy(virtual = 3)),
                all.gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
            )
            assertEquals(Instant.parse("2026-12-01T10:00:00Z"), all.gives.last().createdAt)
            assertEquals(listOf(dropped.copy(createdAt = Instant.parse("2026-12-01T10:02:00Z"))), storage.listKeyGives(ReceiptFilter(uuid = buyer, crateId = "beta"), 0, 10).gives.map { it.copy(id = 0) })
            assertEquals(5, storage.listKeyGives(ReceiptFilter(playerName = "bUYER"), 0, 10).total)
            val window = ReceiptFilter(uuid = buyer, createdFrom = Instant.parse("2026-12-01T10:01:00Z"), createdBefore = Instant.parse("2026-12-01T10:03:00Z"))
            assertEquals(listOf(dropped, storeGive), storage.listKeyGives(window, 0, 10).gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) })
            val second = storage.listKeyGives(ReceiptFilter(uuid = buyer), 2, 2)
            assertEquals(5, second.total)
            assertEquals(listOf(dropped, storeGive), second.gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) })
            assertEquals(
                listOf(batchGives[1], allGive),
                storage.listKeyGives(ReceiptFilter(uuid = other), 0, 10).gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
            )
        }
    }

    @Test
    fun `slate audit answers a player who never got keys given to a full inventory from one command`() = runTest {
        val playerId = UUID.randomUUID()
        val player = mockk<Player> {
            every { uniqueId } returns playerId
            every { name } returns "Buyer"
        }
        val crate = mockk<CrateDefinition> {
            every { id } returns "alpha"
            every { name } returns "Alpha"
        }
        val keys = mockk<KeyService>()
        coEvery { keys.deliverPhysicalKeys(player, match { it.id == "alpha" }, 5, InventoryFull.DROP) } returns
            PhysicalKeyDelivery(0, 5, 0, KeyDropLocation("world", 10, 64, -3))
        withStorage { storage ->
            storage.recordOpenOperation(receiptCreate("op-1", "req-1", playerId, "alpha", playerName = "Buyer"), debitVirtualKeys = false)
            val fullInventory = KeyGives(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                keyService = keys,
                storage = storage,
                identity = ServerIdentity("server-a"),
                crates = { id -> crate.takeIf { id == "alpha" } },
                onlinePlayer = { id -> player.takeIf { id == playerId } },
                onlinePlayers = { listOf(player) },
                inventoryFull = { InventoryFull.DROP },
                loading = { false },
                buildKey = { _, _ -> },
                notify = { _, _, _ -> },
            )
            runSlateCommand("slate key give $playerId alpha 5 --physical --transaction tbx-full", storage) {
                withKeyCommandServices(storage)
                every { Bukkit.getPlayer(playerId) } returns player
                every { SlateAPI.plugin()!!.keyGives } returns fullInventory
            }

            val (sender, messages) = runSlateCommand("slate audit --player $playerId", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify { messages.send(sender, MessageKeys.AUDIT_LIST_ROW, match { it["crate"] == "alpha" }) }
            verify { messages.send(sender, MessageKeys.AUDIT_GIVES_HEADER, mapOf<String, Any?>("first" to 1L, "last" to 1L, "total" to 1)) }
            verify(exactly = 1) {
                messages.send(
                    sender,
                    MessageKeys.AUDIT_GIVE_ROW,
                    match {
                        it["player"] == "Buyer" && it["amount"] == 5 && it["keyType"] == "physical" && it["crate"] == "alpha" &&
                            it["source"] == "store" && it["server"] == "server-a"
                    },
                )
            }
            verify(exactly = 1) {
                messages.render(MessageKeys.AUDIT_GIVE_DROPPED, mapOf<String, Any?>("amount" to 5, "location" to "world 10 64 -3"))
            }
            verify(exactly = 0) { messages.render(MessageKeys.AUDIT_GIVE_PLACED, any()) }
            verify(exactly = 0) { messages.send(sender, MessageKeys.AUDIT_LIST_FOOTER, any()) }

            val (stateSender, stateMessages) = runSlateCommand("slate audit --player $playerId --state key_consumed", storage) {
                every { SlateAPI.storageService() } returns storage
            }

            verify(exactly = 0) { stateMessages.send(stateSender, MessageKeys.AUDIT_GIVES_HEADER, any()) }
            verify(exactly = 0) { stateMessages.send(stateSender, MessageKeys.AUDIT_GIVES_EMPTY, any()) }
        }
    }

    @Test
    fun `an offline give to a full inventory is delivered on the next join and exactly once over three rejoins`() = runTest {
        for (inventoryFull in InventoryFull.entries) {
            val playerId = UUID.randomUUID()
            withStorage { storage ->
                val delivered = AtomicInteger()
                val keys = mockk<KeyService>()
                val feet = KeyDropLocation("world", 4, 70, -8)
                coEvery { keys.deliverPhysicalKeys(any(), any(), 2, any()) } answers {
                    delivered.incrementAndGet()
                    if (arg<InventoryFull>(3) == InventoryFull.DROP) PhysicalKeyDelivery(0, 2, 0, feet) else PhysicalKeyDelivery(0, 0, 2)
                }
                val crate = mockk<CrateDefinition> {
                    every { id } returns "alpha"
                    every { name } returns "Alpha"
                }
                val player = mockk<Player> {
                    every { uniqueId } returns playerId
                    every { name } returns "Buyer"
                }
                var online: Player? = null
                val told = CopyOnWriteArrayList<String>()
                val job = SupervisorJob()
                val gives = KeyGives(
                    scope = CoroutineScope(job + Dispatchers.IO),
                    keyService = keys,
                    storage = storage,
                    identity = ServerIdentity("server-a"),
                    crates = { id -> crate.takeIf { id == "alpha" } },
                    onlinePlayer = { id -> online?.takeIf { id == playerId } },
                    onlinePlayers = { listOfNotNull(online) },
                    inventoryFull = { inventoryFull },
                    loading = { false },
                    buildKey = { _, _ -> },
                    notify = { _, key, _ -> told += key },
                )

                assertTrue(gives.queue(playerId, "Buyer", crate, 2, silent = false, KeyGiveSource.COMMAND))
                job.children.toList().forEach { it.join() }
                assertEquals(0, delivered.get())

                online = player
                repeat(3) {
                    gives.onJoin(mockk<PlayerJoinEvent> { every { this@mockk.player } returns player })
                    job.children.toList().forEach { it.join() }
                }

                assertEquals(1, delivered.get(), inventoryFull.id)
                assertFalse(storage.hasQueuedKeyGives(playerId))
                assertEquals(emptyList<QueuedKeyGive>(), storage.listHeldKeyGives(10, Instant.now().plusSeconds(60)))
                val queuedGive = KeyGiveRecord(playerId, "Buyer", "alpha", KeyType.Physical, 2, KeyGiveSource.COMMAND, queued = 2, serverId = "server-a")
                val deliveredGive = queuedGive.copy(source = KeyGiveSource.OFFLINE_DELIVERY, queued = 0)
                val recorded = storage.listKeyGives(ReceiptFilter(uuid = playerId), 0, 10)
                assertEquals(2, recorded.total)
                if (inventoryFull == InventoryFull.DROP) {
                    assertEquals(listOf(MessageKeys.KEYS_PHYSICAL_DROPPED), told.toList())
                    assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))
                    assertEquals(
                        listOf(deliveredGive.copy(dropped = 2, droppedAt = feet), queuedGive),
                        recorded.gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
                    )
                } else {
                    assertEquals(listOf(MessageKeys.KEYS_OVERFLOW_VIRTUAL), told.toList())
                    assertEquals(2, storage.getVirtualKeys(playerId, "alpha"))
                    assertEquals(
                        listOf(deliveredGive.copy(virtual = 2), queuedGive),
                        recorded.gives.map { it.copy(id = 0, createdAt = Instant.EPOCH) },
                    )
                }
            }
        }
    }

    @Test
    fun `a physical give to an offline player by command is queued, and a store repeat queues nothing`() = runTest {
        val playerId = UUID.randomUUID()
        withStorage { storage ->
            val command = "slate key give $playerId alpha 2 --physical --transaction tbx-offline"
            val replies = (1..2).map { runSlateCommand(command, storage) { withKeyCommandServices(storage) } }

            verify(exactly = 1) {
                replies[0].second.send(replies[0].first, MessageKeys.KEYS_GIVE_SUCCESS, match { it["message"].toString().startsWith("Queued 2 physical") })
            }
            verify(exactly = 1) {
                replies[1].second.send(replies[1].first, MessageKeys.KEYS_GIVE_REPEATED, match { it["transaction"] == "tbx-offline" })
            }
            val queued = storage.takeQueuedKeyGives(playerId, "server-a:run:1", "server-a").single()
            assertEquals(Triple("alpha", 2, "tbx-offline"), Triple(queued.crateId, queued.amount, queued.transactionId))
            assertEquals(0, storage.getVirtualKeys(playerId, "alpha"))
        }
    }

    @Test
    fun `a transaction id is refused on a take and when it is missing or too long, and nothing changes`() = runTest {
        val playerId = UUID.randomUUID()
        val tooLong = "t".repeat(KeyDelivery.MAX_TRANSACTION_ID_LENGTH + 1)
        withStorage { storage ->
            storage.setVirtualKeys(playerId, "alpha", 4)

            val take = runSlateCommand("slate key take $playerId alpha 1 --transaction tbx-1", storage) { withKeyCommandServices(storage) }
            val missing = runSlateCommand("slate key give $playerId alpha 1 --transaction", storage) { withKeyCommandServices(storage) }
            val long = runSlateCommand("slate key give $playerId alpha 1 --transaction $tooLong", storage) { withKeyCommandServices(storage) }

            verify { take.second.send(take.first, MessageKeys.KEYS_TRANSACTION_GIVE_ONLY, any()) }
            verify { missing.second.send(missing.first, MessageKeys.KEYS_TRANSACTION_INVALID, any()) }
            verify { long.second.send(long.first, MessageKeys.KEYS_TRANSACTION_INVALID, any()) }
            assertEquals(4, storage.getVirtualKeys(playerId, "alpha"))
        }
    }

    @Test
    fun `a virtual give names a player the server never cached through a profile lookup`() = runTest {
        val looked = UUID.randomUUID()
        val previous = KeyCommand.playerLookup
        KeyCommand.playerLookup = PlayerLookup { name -> looked.takeIf { name == "NewBuyer" } }
        try {
            withStorage { storage ->
                runSlateCommand("slate key give NewBuyer alpha 2 --transaction tbx-9", storage) { withKeyCommandServices(storage) }
                runSlateCommand("slate key give NewBuyer alpha 2 --transaction tbx-9", storage) { withKeyCommandServices(storage) }
                val (sender, messages) =
                    runSlateCommand("slate key give Nobody alpha 2", storage) { withKeyCommandServices(storage) }

                assertEquals(2, storage.getVirtualKeys(looked, "alpha"))
                verify { messages.send(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND, any()) }
                assertEquals(
                    listOf("NewBuyer" to KeyGiveSource.STORE),
                    storage.listKeyGives(ReceiptFilter(playerName = "newbuyer"), 0, 10).gives.map { it.playerName to it.source },
                )
            }
        } finally {
            KeyCommand.playerLookup = previous
        }
    }

    /**
     * Gives the commands of [runSlateCommand] a server that knows no player by name and an offline player for every
     * UUID, a crate `alpha`, and the key service and key gives over [storage], with no player online.
     */
    private fun withKeyCommandServices(storage: TaffyStorage) {
        val server = mockk<Server>()
        every { server.getPlayerExact(any()) } returns null
        every { server.getOfflinePlayerIfCached(any()) } returns null
        every { server.getOfflinePlayer(any<UUID>()) } answers {
            val id = firstArg<UUID>()
            mockk<OfflinePlayer> {
                every { uniqueId } returns id
                every { name } returns null
                every { hasPlayedBefore() } returns false
            }
        }
        every { Bukkit.getServer() } returns server
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(any()) } returns null
        val alpha = mockk<CrateDefinition> {
            every { id } returns "alpha"
            every { name } returns "Alpha"
        }
        every { crateManager.byId("alpha") } returns alpha
        every { SlateAPI.crateManager() } returns crateManager
        val keys = KeyServiceImpl(crateManager, storage, mockk<Dispatcher>())
        every { SlateAPI.keyService() } returns keys
        every { SlateAPI.storageService() } returns storage
        every { SlateAPI.scheduler() } returns null
        every { Bukkit.getPlayer(any<UUID>()) } returns null
        every { SlateAPI.plugin()!!.keyGives } returns KeyGives(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            keyService = keys,
            storage = storage,
            identity = ServerIdentity("server-a"),
            crates = crateManager::byId,
            onlinePlayer = { null },
            onlinePlayers = { emptyList() },
            inventoryFull = { InventoryFull.DROP },
            loading = { false },
            buildKey = { _, _ -> },
            notify = { _, _, _ -> },
        )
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

            val results = RaceRunner.race(RACE_CONTENDERS) { index ->
                runBlocking {
                    runCatching {
                        storage.recordOpenOperation(receiptCreate("op-$index", "req-1", playerId, "legendary"), true)
                    }
                }
            }

            val busy = results.mapNotNull { it.exceptionOrNull() }.filter { it.isSqliteBusy() }
            assertTrue(busy.isEmpty()) { busy.joinToString("\n") { it.stackTraceToString() } }
            assertEquals(1, results.count { it.getOrNull() != null })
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
    private suspend fun runSlateCommand(
        command: String,
        storage: TaffyStorage,
        configure: () -> Unit = {},
    ): Pair<CommandSender, SlateMessages> {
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
            mockkStatic(Bukkit::class)
            configure()
            val dispatcher = CommandDispatcher<CommandSourceStack>()
            dispatcher.root.addChild(SlateCommands.adminRoot())
            dispatcher.execute(command, source)
            launched.children.toList().forEach { it.join() }
        } finally {
            unmockkStatic(Bukkit::class)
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

    /**
     * Runs [block] on storage started on the test's database, then shuts it down and fails when storage logged or
     * reported [SQLITE_BUSY][isSqliteBusy].
     */
    private suspend fun withStorage(clock: Clock = Clock.systemUTC(), block: suspend (TaffyStorage) -> Unit) {
        val log = CapturedLog()
        val reported = CopyOnWriteArrayList<Throwable>()
        val errors = ErrorReports().apply { install { _, error -> reported += error } }
        val storage = TaffyStorage(storagePlugin(dataPath, log.logger), errors, database.settings, clock)
        try {
            storage.initialize()
            block(storage)
        } finally {
            storage.shutdown()
        }
        assertNoSqliteBusy(log, reported)
    }

    /** What one round of the placeholders `virtual_keys`, `pity`, `opens`, `pending_count` and `recent_operation_state` read. */
    private data class PlaceholderValues(val keys: Int, val pity: Int, val opens: Int, val pending: Int, val receipts: Int) {
        /** Whether each value lies between what no opening and all [openings] openings, from a balance of [openings] keys, leave. */
        fun within(openings: Int): Boolean =
            keys in 0..openings && pity in 0..openings && opens in 0..openings && pending == 0 && receipts in 0..1
    }

    /** A clock that reads [now], which a test moves. */
    private class SteppedClock(@Volatile var now: Instant) : Clock() {
        override fun getZone(): java.time.ZoneId = java.time.ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val RACE_CONTENDERS = 100
        const val RACE_START = 1_000
        const val RACE_GIVE = 5
        const val RACE_TAKE = 2

        /** The rounds of placeholder reads each reader of a race makes. */
        const val PLACEHOLDER_READS = 5

        /** The online players of a give-all test. */
        const val GIVE_ALL_PLAYERS = 50

        /** The servers that run one give-all at the same time. */
        const val GIVE_ALL_SERVERS = 8

        val DATABASE_NAMES = mapOf(
            Dialect.SQLITE to "SQLite",
            Dialect.MYSQL to "MySQL",
            Dialect.MARIADB to "MariaDB",
            Dialect.POSTGRES to "PostgreSQL",
        )

        val SLATE_TABLES = setOf(
            "key_gives",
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
            "key_deliveries",
            "queued_key_gives",
        )
    }
}
