package so.alaz.slate.key

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.QueuedDelivery
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class KeyGiveAllTest {
    private val crate = mockk<CrateDefinition> {
        every { id } returns "alpha"
        every { name } returns "Alpha"
    }
    private val storage = mockk<StorageService>(relaxed = true)
    private val told = CopyOnWriteArrayList<Pair<UUID, String>>()
    private val online = mutableMapOf<UUID, Player>()
    private val logged = CopyOnWriteArrayList<LogRecord>()

    @BeforeEach
    fun captureLog() {
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    logged += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports())
    }

    @AfterEach
    fun restoreLog() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    private fun warnings(): List<String> = logged.filter { it.level == Level.WARNING }.map { it.message }

    private fun keyGives(
        keyService: KeyService = mockk(relaxed = true),
        buildKey: suspend (Player?, CrateDefinition) -> Unit = { _, _ -> },
    ) = KeyGives(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        keyService = keyService,
        storage = storage,
        identity = ServerIdentity("server-a"),
        crates = { id -> crate.takeIf { id == "alpha" } },
        onlinePlayer = { id -> online[id] },
        onlinePlayers = { online.values.toList() },
        inventoryFull = { InventoryFull.DROP },
        loading = { false },
        buildKey = buildKey,
        notify = { player, key, _ -> told += player.uniqueId to key },
    )

    private fun player(): Player {
        val id = UUID.randomUUID()
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns id
        every { player.name } returns "P-$id"
        online[id] = player
        return player
    }

    @Test
    fun `virtual keys are credited in one storage call per batch and each player is told`() = runTest {
        val players = List(5) { player() }
        val ids = players.map(Player::getUniqueId)
        val batches = CopyOnWriteArrayList<List<UUID>>()
        val records = CopyOnWriteArrayList<KeyGiveRecord>()
        coEvery { storage.addVirtualKeysToEach(any(), "alpha", 3, any()) } answers {
            batches += firstArg<Collection<UUID>>().toList()
            records += arg<List<KeyGiveRecord>>(3)
        }

        val result = KeyGiveAll(storage, keyGives(), batchSize = 2).giveVirtual(players, crate, 3, silent = false, transactionId = null)

        assertEquals(listOf(ids.subList(0, 2), ids.subList(2, 4), ids.subList(4, 5)), batches.toList())
        assertEquals(
            ids.map { KeyGiveRecord(it, "P-$it", "alpha", KeyType.Virtual, 3, KeyGiveSource.GIVE_ALL, virtual = 3, serverId = "server-a") },
            records.toList(),
        )
        assertEquals(GiveAllResult(players = 5, given = 5, queued = 0, repeated = 0, failed = 0), result)
        assertEquals(ids.map { it to MessageKeys.KEYS_VIRTUAL_RECEIVED }, told.toList())
        assertEquals(emptyList<String>(), warnings())
        coVerify(exactly = 0) { storage.addVirtualKeys(any(), any(), any()) }
    }

    @Test
    fun `with a transaction id each batch records its deliveries and a player already given gets nothing`() = runTest {
        val players = List(4) { player() }
        val ids = players.map(Player::getUniqueId)
        val alreadyGiven = setOf(ids[1], ids[2])
        val batches = CopyOnWriteArrayList<List<KeyDelivery>>()
        coEvery { storage.recordKeyDeliveries(any(), true, any()) } answers {
            val deliveries = firstArg<List<KeyDelivery>>()
            batches += deliveries
            deliveries.filter { it.uuid !in alreadyGiven }
        }

        val result = KeyGiveAll(storage, keyGives(), batchSize = 3).giveVirtual(players, crate, 2, silent = false, transactionId = "tbx-1")

        assertEquals(listOf(3, 1), batches.map { it.size })
        assertTrue(batches.flatten().all { it == KeyDelivery("tbx-1", it.uuid, "alpha", 2, KeyType.Virtual) })
        assertEquals(GiveAllResult(players = 4, given = 2, queued = 0, repeated = 2, failed = 0), result)
        assertEquals(listOf(ids[0], ids[3]), told.map { it.first })
        coVerify(exactly = 0) { storage.addVirtualKeysToEach(any(), any(), any(), any()) }
    }

    @Test
    fun `a batch whose transaction fails is counted as failed, its players are named, and the next batch still runs`() = runTest {
        val players = List(4) { player() }
        val ids = players.map(Player::getUniqueId)
        coEvery { storage.addVirtualKeysToEach(match<Collection<UUID>> { ids[0] in it }, "alpha", 1, any()) } throws IllegalStateException("database down")

        val result = KeyGiveAll(storage, keyGives(), batchSize = 2).giveVirtual(players, crate, 1, silent = true, transactionId = null)

        assertEquals(GiveAllResult(players = 4, given = 2, queued = 0, repeated = 0, failed = 2, failure = "database down"), result)
        coVerify(exactly = 1) { storage.addVirtualKeysToEach(listOf(ids[2], ids[3]), "alpha", 1, any()) }
        assertEquals(emptyList<Pair<UUID, String>>(), told.toList())
        val missed = warnings().single()
        assertTrue(missed.contains("gave no key to 2 of 4 player(s) (database down)")) { missed }
        assertTrue(missed.endsWith(": ${players[0].name}, ${players[1].name}")) { missed }
    }

    @Test
    fun `physical keys are put in each inventory on that player's own thread, one batch after another`() = runTest {
        val players = List(5) { player() }
        val dispatcher = FakeDispatcher()
        val keyService = KeyServiceImpl(mockk<CrateManager>(), storage, dispatcher)
        val key = mockk<ItemStack>(relaxed = true)
        every { key.type } returns Material.TRIPWIRE_HOOK
        players.forEach { every { it.inventory.addItem(*anyVararg()) } returns hashMapOf() }
        val recorded = CopyOnWriteArrayList<List<QueuedDelivery>>()
        coEvery { storage.queueKeyDeliveries(any(), any(), "server-a") } answers {
            val queued = firstArg<List<QueuedDelivery>>()
            recorded += queued
            queued.map { it.give.copy(id = recorded.size.toLong() * 10 + queued.indexOf(it)) }
        }
        coEvery { storage.settleQueuedKeyGive(any(), any(), 0, any()) } returns true
        mockkStatic(Bukkit::class)
        mockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
        try {
            every { Bukkit.getPlayer(any<UUID>()) } answers { online[firstArg()] }
            every { Material.TRIPWIRE_HOOK.maxStackSize } returns 64
            every { KeyItems.mint(crate, any()) } returns key
            every { PhysicalKeyUtil.markAsKey(key, crate) } returns key
            val giveAll = KeyGiveAll(storage, keyGives(keyService), batchSize = 2)

            dispatcher.hold()
            val giving = async { giveAll.givePhysical(players, crate, 1, silent = false, transactionId = "tbx-all") }
            testScheduler.runCurrent()
            val heldPerBatch = mutableListOf<Int>()
            val recordedPerBatch = mutableListOf<Int>()
            while (dispatcher.held() > 0) {
                heldPerBatch += dispatcher.held()
                recordedPerBatch += recorded.size
                dispatcher.runHeld()
                dispatcher.hold()
                testScheduler.runCurrent()
            }
            dispatcher.runHeld()
            val result = giving.await()

            assertEquals(listOf(2, 2, 1), heldPerBatch)
            assertEquals(listOf(1, 2, 3), recordedPerBatch)
            assertEquals(listOf(2, 2, 1), recorded.map { it.size })
            assertTrue(recorded.flatten().all { it.held && it.delivery.transactionId == "tbx-all" })
            assertEquals(players.map { ThreadTag.entity(it.uniqueId) }, dispatcher.tags())
            assertEquals(GiveAllResult(players = 5, given = 5, queued = 0, repeated = 0, failed = 0), result)
            assertEquals(players.map { it.uniqueId to MessageKeys.KEYS_PHYSICAL_RECEIVED }.toSet(), told.toSet())
        } finally {
            unmockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical give whose player left is queued, and a repeated delivery gives nothing`() = runTest {
        val stays = player()
        val leaves = player()
        val repeat = player()
        val keyService = mockk<KeyService>()
        coEvery { keyService.deliverPhysicalKeys(stays, crate, 1, InventoryFull.DROP) } returns PhysicalKeyDelivery(1, 0, 0)
        coEvery { keyService.deliverPhysicalKeys(leaves, crate, 1, InventoryFull.DROP) } throws
            so.alaz.taffy.platform.EntityUnavailableException(leaves.uniqueId)
        coEvery { storage.queueKeyDeliveries(any(), any(), "server-a") } answers {
            firstArg<List<QueuedDelivery>>().filter { it.delivery.uuid != repeat.uniqueId }.mapIndexed { index, queued ->
                queued.give.copy(id = index + 1L)
            }
        }
        coEvery { storage.settleQueuedKeyGive(any(), any(), 0, any()) } returns true
        coEvery { storage.releaseQueuedKeyGive(any(), any(), any()) } returns true

        val result = KeyGiveAll(storage, keyGives(keyService)).givePhysical(
            listOf(stays, leaves, repeat),
            crate,
            1,
            silent = true,
            transactionId = "tbx-2",
        )

        assertEquals(GiveAllResult(players = 3, given = 1, queued = 1, repeated = 1, failed = 0), result)
        coVerify(exactly = 0) { keyService.deliverPhysicalKeys(repeat, any(), any(), any()) }
        val leftId = leaves.uniqueId
        coVerify(exactly = 1) {
            storage.releaseQueuedKeyGive(
                any(),
                any(),
                match { it.uuid == leftId && it.source == KeyGiveSource.GIVE_ALL && it.queued == 1 && it.transactionId == "tbx-2" },
            )
        }
        val stayId = stays.uniqueId
        coVerify(exactly = 1) { storage.settleQueuedKeyGive(any(), any(), 0, match { it.uuid == stayId && it.placed == 1 }) }
        coVerify(exactly = 0) { storage.cancelKeyDelivery(any(), any(), any()) }
    }

    @Test
    fun `the players of a physical batch whose record failed and of a give that gave nothing are named on one line`() = runTest {
        val first = player()
        val second = player()
        val keyService = mockk<KeyService>()
        coEvery { storage.queueKeyDeliveries(match { it.single().delivery.uuid == first.uniqueId }, any(), any()) } throws
            IllegalStateException("database down")
        val buildKey: suspend (Player?, CrateDefinition) -> Unit = { target, _ ->
            if (target === second) throw so.alaz.slate.crate.CrateConfigException("no key item")
        }

        val result = KeyGiveAll(storage, keyGives(keyService, buildKey), batchSize = 1).givePhysical(
            listOf(first, second),
            crate,
            1,
            silent = true,
            transactionId = "tbx-3",
        )

        assertEquals(GiveAllResult(players = 2, given = 0, queued = 0, repeated = 0, failed = 2, failure = "database down"), result)
        val missed = warnings().single()
        assertTrue(missed.contains("gave no key to 2 of 2 player(s) (database down)")) { missed }
        assertTrue(missed.endsWith(": ${first.name}, ${second.name}")) { missed }
    }

    @Test
    fun `a give-all started once its key gives have closed runs no batch and names every player`() = runTest {
        val players = List(3) { player() }
        val gives = keyGives()
        assertEquals(0, gives.close(Duration.ZERO))

        val result = KeyGiveAll(storage, gives, batchSize = 2).giveVirtual(players, crate, 1, silent = false, transactionId = null)

        assertEquals(
            GiveAllResult(players = 3, given = 0, queued = 0, repeated = 0, failed = 3, failure = "Slate disabled before their batch ran"),
            result,
        )
        coVerify(exactly = 0) { storage.addVirtualKeysToEach(any(), any(), any(), any()) }
        val (stopped, missed) = warnings()
        assertTrue(stopped.contains("2 of 2 batch(es)")) { stopped }
        assertTrue(missed.endsWith(": " + players.joinToString(", ") { it.name })) { missed }
    }

    @Test
    fun `key gives close only after the running give-all batch ends, and the batches after it are not run`() = runTest {
        val players = List(3) { player() }
        val gives = keyGives()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { storage.addVirtualKeysToEach(any(), "alpha", 1, any()) } coAnswers {
            started.complete(Unit)
            release.await()
        }

        val giving = async(Dispatchers.Default) {
            KeyGiveAll(storage, gives, batchSize = 2).giveVirtual(players, crate, 1, silent = true, transactionId = null)
        }
        started.await()
        assertEquals(1, gives.close(Duration.ofMillis(50)))
        release.complete(Unit)
        assertEquals(0, gives.close(Duration.ofSeconds(5)))
        val result = giving.await()

        assertEquals(GiveAllResult(players = 3, given = 2, queued = 0, repeated = 0, failed = 1, failure = "Slate disabled before their batch ran"), result)
        coVerify(exactly = 1) { storage.addVirtualKeysToEach(any(), any(), any(), any()) }
        assertTrue(warnings().last().endsWith(": ${players[2].name}")) { warnings().toString() }
    }
}
