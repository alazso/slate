package so.alaz.slate.opening

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.player.ClaimService
import so.alaz.slate.prize.PrizeEngineImpl
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenTransition
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.TestDatabase
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.slate.storage.receiptCreate
import so.alaz.slate.storage.storagePlugin
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.Storage
import so.alaz.taffy.test.FaultyDataSource

/**
 * Stops an opening and a claim at each point they can stop, on a new database [databases] makes for each run, then
 * starts again, runs startup recovery and a claim, and checks that every key, cost, item, grant, message and reward
 * command ends refunded once or given once, never both, or is listed for staff.
 *
 * A server stop is a kill through [FaultyDataSource] after a number of statements or at a `Player#saveData` call:
 * from then on no statement runs, and no key, item, money, message or command moves, as when the server process dies.
 * What the player held and was not saved with `Player#saveData` is lost. A commit whose outcome is unknown is a failed commit through [FaultyDataSource] that was
 * or was not written, after which the server runs on and saves its players when it stops.
 */
@Tag("database")
abstract class OpenRecoveryStageSuite {
    @TempDir
    lateinit var root: Path

    protected abstract fun databases(): TestDatabaseSource

    private val dispatcher = SplitDispatcher()
    private val runs = AtomicInteger()
    private lateinit var world: WorldState

    @BeforeEach
    fun setUp() {
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, ErrorReports())
        mockkStatic(Bukkit::class)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        every { Bukkit.getPluginManager() } returns pluginManager
        every { Bukkit.getServer() } returns server
        every { server.pluginManager } returns pluginManager
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.getPlayer(any<UUID>()) } answers { world.player.takeIf { it.uniqueId == firstArg<UUID>() } }
        every { Bukkit.dispatchCommand(any(), any()) } answers { world.run(secondArg()) }
        FakeItemCodec.install()
        mockkObject(ItemUtil, SlateAPI)
        every { ItemUtil.expandPrizeItem(any(), any()) } answers { listOf(InventorySlots.stack(Material.DIAMOND, PRIZE_DIAMONDS)) }
        val messages = mockk<SlateMessages>(relaxed = true)
        every { messages.sendTemplate(any<CommandSender>(), any(), any(), any()) } answers { world.message(secondArg()) }
        every { SlateAPI.messages() } returns messages
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
        unmockkObject(ItemUtil, SlateAPI)
        FakeItemCodec.uninstall()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
        clearAllMocks()
    }

    @Test
    fun `a physical key opening stopped after each statement ends with each part refunded or given once`() = runTest(timeout = TEST_TIMEOUT) {
        val endings = killAtEachStatement(KeyType.Physical)

        assertCovers(endings)
    }

    @Test
    fun `a virtual key opening stopped after each statement ends with each part refunded or given once`() = runTest(timeout = TEST_TIMEOUT) {
        val endings = killAtEachStatement(KeyType.Virtual)

        assertCovers(endings)
    }

    @Test
    fun `a stop after the physical key is removed and before it is saved leaves the key with the player`() = runTest(timeout = TEST_TIMEOUT) {
        val ending = open(KeyType.Physical) { world.killAtSave = 1 }

        assertExactlyOnce(ending)
        assertEquals(1, ending.keysHeld, ending.toString())
        assertEquals(OpenOperationState.UNKNOWN, ending.receipt?.state, ending.toString())
        assertTrue(ending.listedForStaff, ending.toString())
        assertEquals(emptyList<String>(), ending.commands, ending.toString())
        assertEquals(0, ending.diamonds, ending.toString())
    }

    @Test
    fun `a stop after the items are given and before they are saved lists the items for staff and delivers the rest once`() = runTest(timeout = TEST_TIMEOUT) {
        for (keyType in listOf(KeyType.Physical, KeyType.Virtual)) {
            val itemSave = if (keyType == KeyType.Physical) 2 else 1
            val ending = open(keyType) { world.killAtSave = itemSave }

            assertExactlyOnce(ending)
            assertEquals(0, ending.keysHeld, ending.toString())
            assertEquals(0, ending.diamonds, "items not saved are lost with the process: $ending")
            assertEquals(DeliveryStepStatus.ATTEMPTED, ending.receipt?.itemStep(), ending.toString())
            assertTrue(ending.listedForStaff, ending.toString())
            assertEquals(OpenOperationState.RECOVERABLE, ending.receipt?.state, ending.toString())
            assertEquals(1, ending.grants, ending.toString())
            assertEquals(1, ending.messages, ending.toString())
            assertEquals(PRIZE_COMMANDS, ending.commands, ending.toString())
        }
    }

    @Test
    fun `a physical key opening whose player is unavailable at the key removal fails its one receipt`() = runTest(timeout = TEST_TIMEOUT) {
        val ending = open(KeyType.Physical) { world.unavailableAtRemoval = true }

        assertTrue(ending.failure is EntityUnavailableException, ending.toString())
        assertExactlyOnce(ending)
        assertEquals(1, ending.receipts, ending.toString())
        assertEquals(OpenOperationState.FAILED, ending.receipt?.state, ending.toString())
        assertEquals(1, ending.keysHeld, ending.toString())
        assertEquals(0, ending.charges, ending.toString())
    }

    @Test
    fun `a commit that fails after it was or was not written ends with each part refunded or given once`() = runTest(timeout = TEST_TIMEOUT) {
        val endings = mutableListOf<Ending>()
        for (keyType in listOf(KeyType.Physical, KeyType.Virtual)) {
            val commits = open(keyType) { }.commits
            for (readsBack in listOf(true, false)) {
                for (written in listOf(true, false)) {
                    for (nth in 1..commits) {
                        endings += open(keyType, readsBack) { faults -> faults.failCommit(nth, written, false) }
                    }
                }
            }
        }

        endings.forEach(::assertExactlyOnce)
        endings.filter { it.readsBack }.forEach(::assertResolved)
        assertTrue(endings.any { it.receipt?.state == OpenOperationState.FAILED }, "a commit failure refunds an opening")
        assertTrue(
            endings.any { !it.readsBack && (it.receipt?.state == OpenOperationState.UNKNOWN || it.listedForStaff) },
            "a commit of unknown outcome on a database server leaves an opening to staff",
        )
    }

    @Test
    fun `a claim stopped after each statement gives each pending command once or lists that command for staff`() = runTest(timeout = TEST_TIMEOUT) {
        val unstopped = claimStoppedAfter(null)
        assertEquals(PENDING_COMMANDS, unstopped.commands)
        val endings = (0 until unstopped.statements).map { claimStoppedAfter(it) }

        for (ending in endings) {
            PENDING_COMMANDS.forEach { command ->
                val runs = ending.commands.count { it == command }
                assertTrue(runs <= 1, "$command ran $runs times: $ending")
                assertTrue(runs == 1 || command in ending.unknownCommands, "$command never ran and is not listed: $ending")
            }
            assertTrue(ending.unknownCommands.size <= 1, "more than the running command is left to staff: $ending")
            assertEquals(0, ending.pendingLeft, ending.toString())
        }
        assertTrue(endings.any { it.claimUnknown }, "a claim stopped while giving a prize is listed for staff")
        assertTrue(
            endings.any { !it.claimUnknown && it.commandsBeforeStop.isEmpty() && it.taken },
            "a claim stopped after taking a prize and before giving it gives it back",
        )
    }

    @Test
    fun `a claim of two pending prizes stopped after each statement restores the leftover of a prize it settled`() = runTest(timeout = TEST_TIMEOUT) {
        val prizes = listOf(
            "op-a" to PrizeSnapshot(items = listOf(SnapshotItem.Stack(FakeItemCodec.encoded(Material.DIAMOND), DIAMONDS)), commands = listOf("first %player%")),
            "op-b" to PrizeSnapshot(commands = listOf("second %player%", "third %player%")),
        )
        val unstopped = claimStoppedAfter(null, prizes)
        assertEquals(PRIZE_COMMANDS, unstopped.commands)
        assertEquals(DIAMONDS, unstopped.diamonds)
        assertEquals(DIAMOND_SLOT, unstopped.diamondsBeforeStop, "the first claim keeps what does not fit pending")
        val endings = (0 until unstopped.statements).map { claimStoppedAfter(it, prizes) }

        for (ending in endings) {
            PRIZE_COMMANDS.forEach { command ->
                assertTrue(ending.commands.count { it == command } <= 1, "$command ran twice: $ending")
            }
            assertTrue(ending.diamonds <= DIAMONDS, "diamonds given twice: $ending")
            if (!ending.unknownItems) {
                assertEquals(DIAMONDS, ending.diamonds, "the diamonds were not all given and are not listed: $ending")
            }
            PRIZE_COMMANDS.forEach { command ->
                val runs = ending.commands.count { it == command }
                assertTrue(runs == 1 || command in ending.unknownCommands, "$command never ran and is not listed: $ending")
            }
            val unknownParts = ending.unknownCommands.size + if (ending.unknownItems) 1 else 0
            assertTrue(unknownParts <= 1, "more than the running part is left to staff: $ending")
            assertEquals(0, ending.pendingLeft, ending.toString())
        }
        assertTrue(
            endings.any { it.diamondsBeforeStop == DIAMOND_SLOT && it.diamonds == DIAMONDS && "op-a" !in it.unknownOperations },
            "a claim stopped after it settled the first prize gives its leftover after the restart",
        )
        assertTrue(
            endings.any { it.unknownOperations == setOf("op-b") },
            "a claim stopped while giving the second prize leaves only that prize to staff",
        )
    }

    /** Opens [keyType] once without a stop, then once stopped after each statement that run made. */
    private suspend fun killAtEachStatement(keyType: KeyType): List<Ending> {
        val full = open(keyType) { }
        assertExactlyOnce(full)
        assertEquals(OpenOperationState.DELIVERED, full.receipt?.state, full.toString())
        val endings = (0 until full.statements).map { n -> open(keyType) { faults -> faults.killAfter(n) } }
        endings.forEach(::assertExactlyOnce)
        return endings
    }

    /**
     * Checks that [endings] hold a refund, a delivery with the commands after the first kept pending by startup
     * recovery and given by the claim, and an opening whose state at the stop needs staff.
     */
    private fun assertCovers(endings: List<Ending>) {
        assertTrue(endings.any { it.receipt?.state == OpenOperationState.FAILED && it.keysHeld == 1 }, "an opening is refunded")
        val afterFirst = endings.filter { it.commandsBeforeStop == listOf(command(0)) && it.recovery.keptPending == 1 }
        assertTrue(afterFirst.isNotEmpty(), "an opening stops after step 1 of 3 and recovery keeps steps 2 and 3 pending")
        afterFirst.forEach { assertEquals(PRIZE_COMMANDS, it.commands, it.toString()) }
        assertTrue(endings.any { it.receipt?.state == OpenOperationState.DELIVERED && it.recovery.keptPending == 1 })
    }

    /** Asserts that [ending] gave or refunded each part once, never both, and listed every unknown outcome. */
    private fun assertExactlyOnce(ending: Ending) {
        val receipt = ending.receipt
        assertTrue(ending.keysHeld in 0..1, "keys held: $ending")
        assertTrue(ending.charges - ending.refunds in 0..1, "cost charged and refunded: $ending")
        PRIZE_COMMANDS.forEach { command ->
            assertTrue(ending.commands.count { it == command } <= 1, "$command ran twice: $ending")
        }
        assertTrue(ending.grants <= 1, "grant paid twice: $ending")
        assertTrue(ending.diamonds == 0 || ending.diamonds == PRIZE_DIAMONDS, "items given twice or in part: $ending")
        assertTrue(ending.messages <= 1, "messages sent twice: $ending")
        if (receipt?.itemStep() == DeliveryStepStatus.CONFIRMED) {
            assertEquals(PRIZE_DIAMONDS, ending.diamonds, "items recorded as given are not saved with the player: $ending")
        }
        assertEquals(0, ending.pendingLeft, "pending prizes left after the claim: $ending")
        assertTrue(receipt == null || receipt.state !in OpenRecovery.UNFINISHED, "receipt left unfinished: $ending")
        val unknown = receipt != null &&
            (receipt.state == OpenOperationState.UNKNOWN || receipt.deliverySteps.any { it.status == DeliveryStepStatus.ATTEMPTED })
        assertEquals(unknown, ending.listedForStaff, "an unknown outcome is listed for staff, and only that: $ending")
        assertEquals(RecoverySummary(0, 0, 0, 0), ending.secondRecovery, "a second recovery changes nothing: $ending")

        if (ending.keysHeld == 1) {
            assertEquals(emptyList<String>(), ending.commands, "a refunded opening gave its prize: $ending")
            assertEquals(0, ending.grants, "a refunded opening paid its grant: $ending")
            assertEquals(0, ending.diamonds, "a refunded opening gave its items: $ending")
            assertEquals(0, ending.messages, "a refunded opening sent its messages: $ending")
            assertTrue(
                ending.charges == ending.refunds || receipt?.state == OpenOperationState.UNKNOWN,
                "a refunded opening kept its cost: $ending",
            )
            assertTrue(receipt == null || receipt.state in setOf(OpenOperationState.FAILED, OpenOperationState.UNKNOWN), ending.toString())
            return
        }
        assertTrue(receipt != null, "a key was taken with no receipt: $ending")
        if (receipt!!.state == OpenOperationState.UNKNOWN) return
        assertTrue(receipt.state in setOf(OpenOperationState.DELIVERED, OpenOperationState.RECOVERABLE), ending.toString())
        assertEquals(1, ending.charges - ending.refunds, "a delivered opening charged its cost once: $ending")
        PRIZE_COMMANDS.forEachIndexed { index, command ->
            val ran = ending.commands.count { it == command } == 1
            assertTrue(ran || receipt.commandStep(index) == DeliveryStepStatus.ATTEMPTED, "$command neither ran nor is unknown: $ending")
        }
        val grant = receipt.deliverySteps.single { it.type == DeliveryStep.CURRENCY_GRANT }.status
        assertTrue(ending.grants == 1 || grant == DeliveryStepStatus.ATTEMPTED, "grant neither paid nor unknown: $ending")
        assertTrue(
            ending.diamonds == PRIZE_DIAMONDS || receipt.itemStep() == DeliveryStepStatus.ATTEMPTED,
            "items neither given nor unknown: $ending",
        )
        val messages = receipt.deliverySteps.single { it.type == DeliveryStep.MESSAGES }.status
        assertTrue(ending.messages == 1 || messages == DeliveryStepStatus.ATTEMPTED, "messages neither sent nor unknown: $ending")
    }

    /**
     * Asserts that [ending], whose commits of unknown outcome were read back, left no outcome unknown: the opening was
     * refunded once, or never took the key, or it gave each reward command once, paid its grant once and kept its cost.
     */
    private fun assertResolved(ending: Ending) {
        val receipt = ending.receipt
        assertTrue(receipt?.state != OpenOperationState.UNKNOWN, "a read back commit left the opening unknown: $ending")
        assertTrue(
            receipt == null || receipt.deliverySteps.none { it.status == DeliveryStepStatus.ATTEMPTED },
            "a read back commit left a step of unknown outcome: $ending",
        )
        assertTrue(!ending.listedForStaff, "a read back commit left the opening to staff: $ending")
        if (ending.keysHeld == 1) {
            assertEquals(ending.charges, ending.refunds, "a refunded opening kept its cost: $ending")
            assertEquals(emptyList<String>(), ending.commands, "a refunded opening gave its prize: $ending")
            assertEquals(0, ending.grants, "a refunded opening paid its grant: $ending")
            assertEquals(0, ending.diamonds, "a refunded opening gave its items: $ending")
            assertEquals(0, ending.messages, "a refunded opening sent its messages: $ending")
            assertTrue(receipt == null || receipt.state == OpenOperationState.FAILED, "a refund did not end the receipt: $ending")
            return
        }
        assertEquals(1, ending.charges - ending.refunds, "a delivered opening charged its cost once: $ending")
        PRIZE_COMMANDS.forEach { command ->
            assertEquals(1, ending.commands.count { it == command }, "$command did not run once: $ending")
        }
        assertEquals(1, ending.grants, "the grant was not paid once: $ending")
        assertEquals(PRIZE_DIAMONDS, ending.diamonds, "the items were not given once: $ending")
        assertEquals(1, ending.messages, "the messages were not sent once: $ending")
        assertEquals(OpenOperationState.DELIVERED, receipt?.state, "a delivered opening did not end delivered: $ending")
    }

    private fun OpenOperation.commandStep(index: Int): DeliveryStepStatus? =
        deliverySteps.filter { it.type == DeliveryStep.COMMAND }.getOrNull(index)?.status

    private fun OpenOperation.itemStep(): DeliveryStepStatus? = deliverySteps.singleOrNull { it.type == DeliveryStep.ITEM }?.status

    /**
     * Opens the crate of [keyType] on a new database whose faults [arm] sets once storage is running, with
     * [readsBack] for [TaffyStorage]'s read back of a commit of unknown outcome, or, when it is null, the read back
     * [TaffyStorage] does on that database by default. Then starts again, runs startup recovery twice and a claim, and
     * gives how it ended.
     */
    private suspend fun open(
        keyType: KeyType,
        readsBack: Boolean? = null,
        arm: (FaultyDataSource.Faults) -> Unit,
    ): Ending {
        val dir = Files.createDirectories(root.resolve("run-${runs.incrementAndGet()}"))
        val database = databases().create(dir)
        val readsBackCommits = readsBack ?: (database.dialect == Dialect.SQLITE)
        val crate = crate(keyType)
        world = WorldState(dir, physicalKeys = if (keyType == KeyType.Physical) 1 else 0)
        val playerId = world.player.uniqueId
        withStorage(dir, database) { storage -> if (keyType == KeyType.Virtual) storage.setVirtualKeys(playerId, crate.id, 1) }

        val faulty = database.faultyDataSource()
        world.faulty = faulty
        val storage = faultyStorage(dir, database, faulty, readsBackCommits)
        storage.initialize()
        val pipeline = OpeningPipeline(
            keyService(KeyServiceImpl(crateManager(crate), storage, dispatcher)),
            PrizeEngineImpl(Random(7)),
            StorageBackedPityTracker(storage),
            storage,
            dispatcher,
            CrateEligibilityService(),
            economy = { world.economy },
            serverId = SERVER_ID,
        )
        val statementsBefore = faulty.faults().statements()
        val commitsBefore = faulty.faults().commits()
        arm(faulty.faults())
        val result = runCatching { pipeline.execute(world.player, crate, keyType) }
        val killed = faulty.faults().dead()
        val statements = faulty.faults().statements() - statementsBefore
        val commits = faulty.faults().commits() - commitsBefore
        runCatching { storage.shutdown() }
        val beforeStop = world.commands.toList()
        world.restart(killed)

        return withStorage(dir, database) { restarted ->
            val recovery = OpenRecovery(restarted, dispatcher) { world.economy }
            val later = Instant.now().plusSeconds(RECOVERY_LEAD_SECONDS)
            val server = ServerIdentity(SERVER_ID)
            val first = recovery.recover(later, server)
            val second = recovery.recover(later, server)
            claimService(restarted, crate, server).claimPending(world.player)
            val receipts = restarted.listRecentOpenOperations(10)
            val receipt = receipts.singleOrNull()
            Ending(
                label = "$keyType ${result.exceptionOrNull()?.javaClass?.simpleName ?: result.getOrNull()} killed=$killed",
                readsBack = readsBackCommits,
                failure = result.exceptionOrNull(),
                receipts = receipts.size,
                receipt = receipt,
                keysHeld = world.savedKeys.get() + restarted.getVirtualKeys(playerId, crate.id),
                charges = world.charges.get(),
                refunds = world.refunds.get(),
                grants = world.grants.get(),
                diamonds = world.slots.given[Material.DIAMOND] ?: 0,
                messages = world.messages.get(),
                commands = world.commands.toList(),
                commandsBeforeStop = beforeStop,
                pendingLeft = restarted.getPendingPrizes(playerId).size,
                listedForStaff = restarted.listUnknownOpenOperations(10).any { it.operationId == receipt?.operationId },
                recovery = first,
                secondRecovery = second,
                statements = statements,
                commits = commits,
            )
        }
    }

    /**
     * Claims [prizes], each a receipt id and the pending prize it keeps, on a new database whose connection dies after
     * [killAfter] statements of the claim, or never when it is null, with one empty inventory slot. Then starts again
     * with an empty inventory, runs startup recovery and claims again.
     */
    private suspend fun claimStoppedAfter(
        killAfter: Int?,
        prizes: List<Pair<String, PrizeSnapshot>> = listOf(
            "op-claim" to PrizeSnapshot(commands = PENDING_COMMANDS.map { it.replace(PLAYER_NAME, "%player%") }),
        ),
    ): ClaimEnding {
        val dir = Files.createDirectories(root.resolve("claim-${runs.incrementAndGet()}"))
        val database = databases().create(dir)
        val crate = crate(KeyType.Virtual)
        world = WorldState(dir, physicalKeys = 0)
        val playerId = world.player.uniqueId
        withStorage(dir, database) { storage ->
            for ((operationId, snapshot) in prizes) {
                storage.recordOpenOperation(receiptCreate(operationId, "req-$operationId", playerId, crate.id), debitVirtualKeys = false)
                storage.advanceOpenOperation(
                    operationId,
                    setOf(OpenOperationState.KEY_CONSUMED),
                    OpenTransition(OpenOperationState.RECOVERABLE, "kept pending", prizeId = PRIZE_ID, pending = snapshot),
                )
            }
        }
        world.slots.fill(emptySlots = 1)
        val faulty = database.faultyDataSource()
        world.faulty = faulty
        val storage = faultyStorage(dir, database, faulty, readsBack = database.dialect == Dialect.SQLITE)
        storage.initialize()
        val statementsBefore = faulty.faults().statements()
        killAfter?.let { faulty.faults().killAfter(it) }
        val claims = claimService(storage, crate, ServerIdentity(SERVER_ID))
        runCatching { claims.claimPending(world.player) }
        val statements = faulty.faults().statements() - statementsBefore
        val killed = faulty.faults().dead()
        runCatching { storage.shutdown() }
        val taken = killed && takenRows(database) > 0
        val beforeStop = world.commands.toList()
        val diamondsBeforeStop = world.slots.given[Material.DIAMOND] ?: 0
        world.restart(killed)
        world.slots.clear()

        return withStorage(dir, database) { restarted ->
            val server = ServerIdentity(SERVER_ID)
            OpenRecovery(restarted, dispatcher) { world.economy }.recover(Instant.now().plusSeconds(RECOVERY_LEAD_SECONDS), server)
            claimService(restarted, crate, server).claimPending(world.player)
            val unknown = restarted.listUnknownClaims(10)
            ClaimEnding(
                commands = world.commands.toList(),
                commandsBeforeStop = beforeStop,
                diamonds = world.slots.given[Material.DIAMOND] ?: 0,
                diamondsBeforeStop = diamondsBeforeStop,
                claimUnknown = unknown.isNotEmpty(),
                unknownOperations = unknown.mapNotNull { it.prize.operationId }.toSet(),
                unknownCommands = unknown.flatMap { it.prize.snapshot?.commands.orEmpty() }
                    .map { it.replace("%player%", PLAYER_NAME) },
                unknownItems = unknown.any { it.prize.snapshot?.items.orEmpty().isNotEmpty() },
                pendingLeft = restarted.getPendingPrizes(playerId).size,
                taken = taken,
                statements = statements,
            )
        }
    }

    private fun claimService(storage: TaffyStorage, crate: CrateDefinition, server: ServerIdentity) =
        ClaimService(storage, crateManager(crate), dispatcher, server) { _, message, _ -> world.message(message) }

    /** The pending prize rows a claim holds in [database]. */
    private fun takenRows(database: TestDatabase): Int =
        database.connect().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM pending_prizes WHERE claim_id IS NOT NULL").use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    private fun faultyStorage(dir: Path, database: TestDatabase, faulty: FaultyDataSource, readsBack: Boolean) = TaffyStorage(
        storagePlugin(dir),
        ErrorReports(),
        database.settings,
        readsBackUnknownCommits = readsBack,
        open = { plugin, errors, _, clock -> CompletableFuture.completedFuture(Storage.over(plugin, errors, database.dialect, faulty, "", clock)) },
    )

    private suspend fun <T> withStorage(dir: Path, database: TestDatabase, block: suspend (TaffyStorage) -> T): T {
        val storage = TaffyStorage(storagePlugin(dir), ErrorReports(), database.settings)
        storage.initialize()
        try {
            return block(storage)
        } finally {
            storage.shutdown()
        }
    }

    /** [virtual] for virtual keys, and the physical keys [WorldState.liveKeys] of the player of [world]. */
    private fun keyService(virtual: KeyService): KeyService = object : KeyService by virtual {
        override suspend fun countKeys(player: Player, crate: CrateDefinition, type: KeyType): Int =
            if (type == KeyType.Physical) world.liveKeys.get() else virtual.countKeys(player, crate, type)

        override suspend fun consumeKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean {
            if (type == KeyType.Virtual) return virtual.consumeKey(player, crate, type)
            if (world.unavailableAtRemoval) throw EntityUnavailableException(player.uniqueId)
            if (world.dead) return false
            return world.liveKeys.getAndUpdate { if (it >= crate.requiredKeys) it - crate.requiredKeys else it } >= crate.requiredKeys
        }

        override suspend fun givePhysicalKeys(player: Player, crate: CrateDefinition, amount: Int): Int {
            if (world.dead) return 0
            world.liveKeys.addAndGet(amount)
            return amount
        }

        override fun isKey(item: ItemStack): Boolean = false
    }

    private fun crateManager(crate: CrateDefinition): CrateManager {
        val manager = mockk<CrateManager>(relaxed = true)
        every { manager.byId(crate.id) } returns crate
        return manager
    }

    /**
     * The player, the economy, the prize messages and the reward commands as the server and its plugins hold them, with
     * [physicalKeys] of the crate in the inventory. Once [faulty] is dead nothing of them changes. [savedKeys] and
     * [savedDiamonds] are the physical keys and diamonds the player's saved data holds. The `Player#saveData` call
     * numbered [killAtSave], counted from 1, kills the process instead of saving, and 0 kills at none.
     */
    private inner class WorldState(dir: Path, physicalKeys: Int) {
        var faulty: FaultyDataSource? = null
        var killAtSave = 0
        var unavailableAtRemoval = false
        val liveKeys = AtomicInteger(physicalKeys)
        val savedKeys = AtomicInteger(physicalKeys)
        val savedDiamonds = AtomicInteger()
        val saves = AtomicInteger()
        val charges = AtomicInteger()
        val refunds = AtomicInteger()
        val grants = AtomicInteger()
        val messages = AtomicInteger()
        val commands = CopyOnWriteArrayList<String>()
        val slots = InventorySlots(STORAGE_SLOTS)
        val economy = FakeVaultEconomy(dispatcher)
        val player: Player = player(dir)

        val dead: Boolean
            get() = faulty?.faults()?.dead() == true

        init {
            val withdraw = economy.withdrawAnswer
            economy.withdrawAnswer = { player, amount, start ->
                if (dead) {
                    so.alaz.taffy.hooks.EconomyResult.of(so.alaz.taffy.hooks.EconomyResult.Status.NOT_STARTED)
                } else {
                    withdraw(player, amount, start).also { if (it.moved()) charges.incrementAndGet() }
                }
            }
            economy.depositAnswer = { _, amount ->
                if (dead) {
                    so.alaz.taffy.hooks.EconomyResult.failed("the process is dead")
                } else {
                    if (amount.compareTo(COST) == 0) refunds.incrementAndGet() else grants.incrementAndGet()
                    so.alaz.taffy.hooks.EconomyResult.ok()
                }
            }
        }

        /** Runs the console command [command] unless the process is dead. */
        fun run(command: String): Boolean {
            if (dead) return false
            commands += command
            return true
        }

        /** Sends [template] to the player unless the process is dead, counting it when it is the prize message. */
        fun message(template: String) {
            if (!dead && template == PRIZE_MESSAGE) messages.incrementAndGet()
        }

        private val liveDiamonds: Int
            get() = slots.given[Material.DIAMOND] ?: 0

        /**
         * Starts the server again: a server [killed] lost what the player held and was not saved, and one that stopped
         * saved it.
         */
        fun restart(killed: Boolean) {
            if (killed) {
                liveKeys.set(savedKeys.get())
                slots.clear()
                slots.given.clear()
                if (savedDiamonds.get() > 0) {
                    slots.put(0, Material.DIAMOND, savedDiamonds.get())
                    slots.given[Material.DIAMOND] = savedDiamonds.get()
                }
            } else {
                savedKeys.set(liveKeys.get())
                savedDiamonds.set(liveDiamonds)
            }
            faulty = null
        }

        private fun player(dir: Path): Player {
            val world = mockk<World>()
            every { world.name } returns "world"
            every { world.key } returns NamespacedKey.minecraft("overworld")
            every { world.environment } returns World.Environment.NORMAL
            val player = mockk<Player>(relaxed = true)
            val playerId = UUID.nameUUIDFromBytes(dir.toString().toByteArray())
            every { player.uniqueId } returns playerId
            every { player.name } returns PLAYER_NAME
            every { player.world } returns world
            val inventory = mockk<PlayerInventory>(relaxed = true)
            slots.install(inventory)
            every { inventory.maxStackSize } returns 99
            every { player.inventory } returns inventory
            every { player.hasPermission(any<String>()) } returns true
            every { player.saveData() } answers {
                if (dead) return@answers
                if (saves.incrementAndGet() == killAtSave) {
                    faulty?.faults()?.kill()
                } else {
                    savedKeys.set(liveKeys.get())
                    savedDiamonds.set(liveDiamonds)
                }
            }
            return player
        }
    }

    /** How one opening ended after the server started again, startup recovery ran and the player claimed. */
    private data class Ending(
        val label: String,
        val readsBack: Boolean,
        val failure: Throwable?,
        val receipts: Int,
        val receipt: OpenOperation?,
        val keysHeld: Int,
        val charges: Int,
        val refunds: Int,
        val grants: Int,
        val diamonds: Int,
        val messages: Int,
        val commands: List<String>,
        val commandsBeforeStop: List<String>,
        val pendingLeft: Int,
        val listedForStaff: Boolean,
        val recovery: RecoverySummary,
        val secondRecovery: RecoverySummary,
        val statements: Int,
        val commits: Int,
    )

    /** How one claim ended after the server started again, startup recovery ran and the player claimed again. */
    private data class ClaimEnding(
        val commands: List<String>,
        val commandsBeforeStop: List<String>,
        val diamonds: Int,
        val diamondsBeforeStop: Int,
        val claimUnknown: Boolean,
        val unknownOperations: Set<String>,
        val unknownCommands: List<String>,
        val unknownItems: Boolean,
        val pendingLeft: Int,
        val taken: Boolean,
        val statements: Int,
    )

    private companion object {
        const val PLAYER_NAME = "Alex"
        const val PRIZE_ID = "reward"
        const val RECOVERY_LEAD_SECONDS = 5L
        const val SERVER_ID = "server-a"
        val TEST_TIMEOUT = 10.minutes
        const val STORAGE_SLOTS = 36
        const val DIAMOND_SLOT = 64
        const val DIAMONDS = 100
        const val PRIZE_DIAMONDS = 3
        const val PRIZE_MESSAGE = "You won the stage prize"
        val COST = BigDecimal("10.00")
        val GRANT = BigDecimal("7")

        fun command(index: Int) = "${listOf("first", "second", "third")[index]} $PLAYER_NAME"

        val PRIZE_COMMANDS = (0..2).map(::command)
        val PENDING_COMMANDS = PRIZE_COMMANDS

        fun crate(keyType: KeyType) = CrateDefinition(
            id = if (keyType == KeyType.Physical) "physical" else "virtual",
            name = "Stage",
            type = CrateType.Unknown,
            requiredKeys = 1,
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            costs = listOf(CrateCost.CurrencyCost(COST, setting = "costs[0].amount")),
            prizes = listOf(
                Prize(
                    id = PRIZE_ID,
                    name = "Reward",
                    tier = null,
                    weight = 1,
                    broadcast = false,
                    broadcastMessage = "",
                    items = listOf(PrizeItem("DIAMOND", amount = PRIZE_DIAMONDS)),
                    commands = listOf("first %player%", "second %player%", "third %player%"),
                    messages = listOf(PRIZE_MESSAGE),
                    grants = listOf(PrizeGrant.CurrencyGrant(GRANT, setting = "prizes.reward.grants[0].amount")),
                ),
            ),
        )
    }
}
