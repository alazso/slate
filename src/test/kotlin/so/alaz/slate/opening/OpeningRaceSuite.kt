package so.alaz.slate.opening

import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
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
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.ClaimSummary
import so.alaz.slate.prize.PrizeEngineImpl
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.ReceiptFilter
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.slate.storage.assertNoSqliteBusy
import so.alaz.slate.storage.storagePlugin
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.test.CapturedLog
import so.alaz.taffy.test.RaceRunner

/**
 * Openings through [OpenService] that race each other and staff key changes, bulk openings, and openings into a full
 * inventory, over storage on the database [databases] makes, one new database per test. Contenders start together
 * through [RaceRunner.race]. The prize of each crate gives [PRIZE_DIAMONDS] diamonds and runs one reward command.
 */
@Tag("database")
abstract class OpeningRaceSuite {
    @TempDir
    lateinit var dataPath: Path

    protected abstract fun databases(): TestDatabaseSource

    private val dispatcher = FakeDispatcher()
    private val racers = ConcurrentHashMap<UUID, Racer>()
    private val commands = CopyOnWriteArrayList<String>()
    private val log = CapturedLog()
    private val reported = CopyOnWriteArrayList<Throwable>()

    /** Runs before each reward command runs, on the thread that runs it. */
    @Volatile
    private var beforeCommand: (String) -> Unit = {}

    private lateinit var storage: TaffyStorage
    private lateinit var keys: KeyServiceImpl
    private lateinit var openService: OpenService
    private lateinit var crateManager: CrateManager

    @BeforeEach
    fun setUp() = runTest {
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, ErrorReports())
        mockkStatic(Bukkit::class)
        val pluginManager = mockk<PluginManager>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        every { Bukkit.getPluginManager() } returns pluginManager
        every { Bukkit.getServer() } returns server
        every { server.pluginManager } returns pluginManager
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.getPlayer(any<UUID>()) } answers { racers[firstArg()]?.player }
        every { Bukkit.dispatchCommand(any(), any()) } answers {
            val command = secondArg<String>()
            beforeCommand(command)
            commands += command
            true
        }
        mockkObject(ItemUtil)
        every { ItemUtil.expandPrizeItem(any(), any()) } answers { listOf(InventorySlots.stack(Material.DIAMOND, PRIZE_DIAMONDS)) }
        FakeItemCodec.install()

        val database = databases().create(dataPath)
        val errors = ErrorReports().apply { install { _, error -> reported += error } }
        storage = TaffyStorage(storagePlugin(dataPath, log.logger), errors, database.settings)
        storage.initialize()
        crateManager = mockk()
        every { crateManager.byId(any()) } answers { CRATES[firstArg()] }
        keys = KeyServiceImpl(crateManager, storage, dispatcher)
        val keyService = keyService(keys)
        val pipeline = OpeningPipeline(
            keyService,
            PrizeEngineImpl(),
            StorageBackedPityTracker(storage),
            storage,
            dispatcher,
            CrateEligibilityService(),
            animator = { null },
        )
        openService = OpenService(crateManager, keyService, pipeline)
    }

    @AfterEach
    fun tearDown() = runTest {
        try {
            storage.shutdown()
            assertNoSqliteBusy(log, reported)
        } finally {
            unmockkStatic(Bukkit::class)
            unmockkObject(ItemUtil)
            FakeItemCodec.uninstall()
            LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
            clearAllMocks()
        }
    }

    @Test
    fun `three players opening one crate at once each get one receipt, one key debit and one delivery`() = runTest(timeout = TEST_TIMEOUT) {
        val players = List(RACE_PLAYERS) { racer("Racer$it", virtualKeys = ROUNDS, physicalKeys = ROUNDS) }
        val virtualUsed = IntArray(RACE_PLAYERS)
        val physicalUsed = IntArray(RACE_PLAYERS)

        repeat(ROUNDS) { round ->
            val entries = List(RACE_PLAYERS) { Entry.entries[(it + round) % Entry.entries.size] }
            val results = RaceRunner.race(RACE_PLAYERS) { index -> runBlocking { open(entries[index], players[index], CRATE) } }

            results.forEachIndexed { index, result -> assertTrue(result.opened) { "${entries[index]} in round $round: $result" } }
            players.forEachIndexed { index, racer ->
                if (entries[index].keyType == KeyType.Physical) physicalUsed[index]++ else virtualUsed[index]++
                val receipts = receipts(racer, CRATE)
                assertEquals(round + 1, receipts.size, "${racer.name}: $receipts")
                receipts.forEach { receipt ->
                    assertEquals(OpenOperationState.DELIVERED, receipt.state, receipt.toString())
                    assertEquals(1, receipt.keysDebited, receipt.toString())
                }
                assertEquals(physicalUsed[index], receipts.count { it.keyType == KeyType.Physical }, receipts.toString())
                assertEquals(ROUNDS - virtualUsed[index], storage.getVirtualKeys(racer.id, CRATE.id), racer.name)
                assertEquals(ROUNDS - physicalUsed[index], racer.physicalKeys.get(), racer.name)
                assertEquals(round + 1, commands.count { it == "reward ${racer.name}" }, commands.toString())
                assertEquals(PRIZE_DIAMONDS * (round + 1), racer.diamonds(), racer.name)
                assertEquals(round + 1, storage.countOpens(racer.id, CRATE.id), racer.name)
                assertEquals(emptyList<Any>(), storage.getPendingPrizes(racer.id), racer.name)
            }
            val all = storage.listRecentOpenOperations(RACE_PLAYERS * ROUNDS * 2)
            assertEquals(RACE_PLAYERS * (round + 1), all.size)
            assertEquals(all.size, all.map { it.operationId }.toSet().size, "each receipt has an id of its own")
        }
    }

    @Test
    fun `one player opening one crate from every entry point at once consumes one key and writes one receipt`() = runTest(timeout = TEST_TIMEOUT) {
        val racer = racer("Clicker", virtualKeys = 3, physicalKeys = 3)
        val rejected = CountDownLatch(Entry.entries.size - 1)
        val waited = AtomicInteger()
        beforeCommand = { if (rejected.await(LATCH_SECONDS, TimeUnit.SECONDS)) waited.incrementAndGet() }

        val results = RaceRunner.race(Entry.entries.size) { index ->
            runBlocking { open(Entry.entries[index], racer, CRATE) }.also { if (it.alreadyOpening) rejected.countDown() }
        }

        assertEquals(1, waited.get(), "the running opening was held until the others were rejected")
        assertEquals(1, results.count { it.opened }, results.toString())
        assertEquals(Entry.entries.size - 1, results.count { it.alreadyOpening }, results.toString())
        val opener = Entry.entries[results.indexOfFirst { it.opened }]
        val receipt = receipts(racer, CRATE).single()
        assertEquals(OpenOperationState.DELIVERED, receipt.state, receipt.toString())
        assertEquals(opener.keyType, receipt.keyType)
        assertEquals(1, receipt.keysDebited)
        val virtualLeft = storage.getVirtualKeys(racer.id, CRATE.id)
        assertEquals(5, virtualLeft + racer.physicalKeys.get(), "one key of six is consumed")
        assertEquals(listOf("reward Clicker"), commands.toList())
        assertEquals(PRIZE_DIAMONDS, racer.diamonds())

        beforeCommand = {}
        assertTrue(open(Entry.ANCHOR, racer, CRATE).opened, "the lock is released once the opening ends")
        assertEquals(2, receipts(racer, CRATE).size)
    }

    @Test
    fun `bulk opens of 1, 2 and the maximum each consume exactly that many keys`() = runTest(timeout = TEST_TIMEOUT) {
        val max = PluginConfig().maxBulkOpenAmount
        for (crate in listOf(CRATE, DOUBLE_KEY_CRATE)) {
            for (amount in listOf(1, 2, max)) {
                val held = (max + 3) * crate.requiredKeys
                val racer = racer("Bulk${crate.requiredKeys}x$amount", virtualKeys = 0, physicalKeys = 0)
                storage.setVirtualKeys(racer.id, crate.id, held)
                val label = "${crate.id} amount $amount"

                val result = openService.openById(racer.player, crate.id, amount) as OpenBatchResult.Executed

                assertEquals(OpenBatchResult.Executed(crate.id, opened = amount, attempted = amount, failure = null), result, label)
                assertEquals(held - amount * crate.requiredKeys, storage.getVirtualKeys(racer.id, crate.id), label)
                val receipts = receipts(racer, crate)
                assertEquals(amount, receipts.size, label)
                receipts.forEach { receipt ->
                    assertEquals(OpenOperationState.DELIVERED, receipt.state, "$label: $receipt")
                    assertEquals(crate.requiredKeys, receipt.keysDebited, "$label: $receipt")
                    assertEquals(KeyType.Virtual, receipt.keyType, "$label: $receipt")
                }
                assertEquals(amount, receipts.map { it.requestId }.toSet().size, label)
                assertEquals(amount, commands.count { it == "reward ${racer.name}" }, label)
                assertEquals(PRIZE_DIAMONDS * amount, racer.diamonds(), label)
                assertEquals(amount, storage.countOpens(racer.id, crate.id), label)
            }
        }
    }

    @Test
    fun `a bulk open of the maximum with fewer keys opens only the keys held and none below zero`() = runTest(timeout = TEST_TIMEOUT) {
        val max = PluginConfig().maxBulkOpenAmount
        val held = max / 2
        val racer = racer("Short", virtualKeys = held, physicalKeys = 0)

        assertEquals(held, openService.maxAffordable(racer.player, CRATE.id, max))
        val result = openService.openById(racer.player, CRATE.id, max) as OpenBatchResult.Executed
        val again = openService.openById(racer.player, CRATE.id, 1) as OpenBatchResult.Executed

        assertEquals(held, result.opened, result.toString())
        assertTrue(result.failedReason in KEY_SHORTAGES, result.toString())
        assertEquals(0, again.opened, again.toString())
        assertTrue(again.failedReason in KEY_SHORTAGES, again.toString())
        assertEquals(0, storage.getVirtualKeys(racer.id, CRATE.id))
        val receipts = receipts(racer, CRATE)
        val (delivered, refused) = receipts.partition { it.state == OpenOperationState.DELIVERED }
        assertEquals(held, delivered.size, receipts.toString())
        assertTrue(delivered.all { it.keysDebited == 1 }, receipts.toString())
        assertEquals(2, refused.size, "the attempt that stopped the batch and the later open are refused: $receipts")
        assertTrue(refused.all { it.state == OpenOperationState.FAILED && it.keysDebited == 0 }, receipts.toString())
        assertEquals(held, commands.count { it == "reward Short" })
        assertEquals(0, openService.maxAffordable(racer.player, CRATE.id, max))
    }

    @Test
    fun `a bulk open racing staff gives and takes of the same keys ends at the exact total`() = runTest(timeout = TEST_TIMEOUT) {
        val max = PluginConfig().maxBulkOpenAmount
        val start = max + KEY_CHANGES
        val racer = racer("Staffed", virtualKeys = start, physicalKeys = 0)

        val results = RaceRunner.race(1 + KEY_CHANGES * 2) { index ->
            runBlocking {
                when {
                    index == 0 -> (openService.openById(racer.player, CRATE.id, max) as OpenBatchResult.Executed).opened
                    index <= KEY_CHANGES -> keys.giveVirtualKeys(racer.id, CRATE.id, 1, silent = true).let { 0 }
                    else -> keys.takeVirtualKeys(racer.id, CRATE.id, 1).let { 0 }
                }
            }
        }

        assertEquals(max, results.first())
        assertEquals(start - max, storage.getVirtualKeys(racer.id, CRATE.id))
        val receipts = receipts(racer, CRATE)
        assertEquals(max, receipts.size)
        assertTrue(receipts.all { it.state == OpenOperationState.DELIVERED && it.keysDebited == 1 }, receipts.toString())
        assertEquals(max, commands.count { it == "reward Staffed" })
    }

    @Test
    fun `an opening into a full inventory keeps the items pending and claims at once deliver them once`() = runTest(timeout = TEST_TIMEOUT) {
        val racer = racer("Packed", virtualKeys = 1, physicalKeys = 0)
        racer.slots.fill()

        val result = openService.openFromInteraction(racer.player, CRATE, null)

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), result)
        assertEquals(0, storage.getVirtualKeys(racer.id, CRATE.id))
        assertEquals(0, racer.diamonds())
        assertEquals(listOf("reward Packed"), commands.toList())
        assertEquals(1, storage.getPendingPrizes(racer.id).size)
        assertEquals(OpenOperationState.RECOVERABLE, receipts(racer, CRATE).single().state)

        val full = claimService("server-a").claimPending(racer.player)
        assertEquals(ClaimSummary(total = 1, delivered = 0, remaining = 1), full)
        assertEquals(0, racer.diamonds())

        racer.slots.clear()
        val shared = claimService("server-a")
        val summaries = RaceRunner.race(CLAIMERS) { index ->
            val claims = if (index < 2) shared else claimService("server-$index")
            runBlocking { claims.claimPending(racer.player) }
        }

        assertEquals(1, summaries.sumOf { it.delivered }, summaries.toString())
        assertEquals(PRIZE_DIAMONDS, racer.diamonds())
        assertEquals(listOf("reward Packed"), commands.toList())
        assertEquals(emptyList<Any>(), storage.getPendingPrizes(racer.id))
        val receipt = receipts(racer, CRATE).single()
        assertEquals(OpenOperationState.DELIVERED, receipt.state, receipt.toString())
        assertEquals(1, receipt.keysDebited)
        assertEquals(ClaimSummary(total = 0, delivered = 0, remaining = 0), shared.claimPending(racer.player))
        assertEquals(PRIZE_DIAMONDS, racer.diamonds())
    }

    /** Opens [crate] once for [racer] through [entry], and gives whether it opened or was rejected as already opening. */
    private suspend fun open(entry: Entry, racer: Racer, crate: CrateDefinition): Attempt = when (entry) {
        Entry.ANCHOR -> Attempt(openService.openFromInteraction(racer.player, crate, null))
        Entry.COMMAND -> {
            val batch = openService.openById(racer.player, crate.id, 1) as OpenBatchResult.Executed
            Attempt(if (batch.opened == 1) OpeningResult.Success("command") else requireNotNull(batch.failure))
        }
        Entry.HELD_KEY -> Attempt(openService.openFromInteraction(racer.player, crate, racer.keyItem))
    }

    private suspend fun receipts(racer: Racer, crate: CrateDefinition): List<OpenOperation> =
        storage.listReceipts(ReceiptFilter(uuid = racer.id, crateId = crate.id), 0, 100).receipts

    private fun claimService(server: String) = ClaimService(storage, crateManager, dispatcher, ServerIdentity(server)) { _, _, _ -> }

    /** [virtual] for virtual keys, and the count [Racer.physicalKeys] for the physical keys a racer holds as its key item. */
    private fun keyService(virtual: KeyService): KeyService = object : KeyService by virtual {
        override suspend fun countKeys(player: Player, crate: CrateDefinition, type: KeyType): Int =
            if (type == KeyType.Physical) racer(player).physicalKeys.get() else virtual.countKeys(player, crate, type)

        override suspend fun consumeKey(player: Player, crate: CrateDefinition, type: KeyType): Boolean {
            if (type == KeyType.Virtual) return virtual.consumeKey(player, crate, type)
            val required = crate.requiredKeys
            return racer(player).physicalKeys.getAndUpdate { if (it >= required) it - required else it } >= required
        }

        override fun isKey(item: ItemStack): Boolean = racers.values.any { it.keyItem === item }

        override fun getCrateForKey(item: ItemStack): CrateDefinition? = if (isKey(item)) CRATE else null
    }

    private fun racer(player: Player): Racer = requireNotNull(racers[player.uniqueId]) { "no racer ${player.name}" }

    /** A new online player named [name] with [virtualKeys] virtual keys and [physicalKeys] held keys of [CRATE]. */
    private suspend fun racer(name: String, virtualKeys: Int, physicalKeys: Int): Racer {
        val racer = Racer(name, physicalKeys)
        racers[racer.id] = racer
        if (virtualKeys > 0) storage.setVirtualKeys(racer.id, CRATE.id, virtualKeys)
        return racer
    }

    /** How a player starts an opening of one crate. */
    private enum class Entry(val keyType: KeyType) {
        /** A click on an anchor without a key of the crate in hand. */
        ANCHOR(KeyType.Virtual),

        /** `/slate open` or the open button of the crate menu, with the amount 1. */
        COMMAND(KeyType.Virtual),

        /** A click on an anchor with a key of the crate in hand. */
        HELD_KEY(KeyType.Physical),
    }

    /** What one opening returned. */
    private data class Attempt(val result: OpeningResult) {
        val opened: Boolean
            get() = result is OpeningResult.Success

        val alreadyOpening: Boolean
            get() = result == OpeningResult.Failure(FailureReason.ALREADY_OPENING)
    }

    /** An online player whose inventory is [slots] and who holds [physicalKeys] keys of [CRATE] as [keyItem]. */
    private class Racer(val name: String, physicalKeys: Int) {
        val id: UUID = UUID.randomUUID()
        val physicalKeys = AtomicInteger(physicalKeys)
        val keyItem = mockk<ItemStack>()
        val slots = InventorySlots(STORAGE_SLOTS)
        val player: Player = mockk(relaxed = true)

        init {
            val world = mockk<World>()
            every { world.name } returns "world"
            every { world.key } returns NamespacedKey.minecraft("overworld")
            every { world.environment } returns World.Environment.NORMAL
            val inventory = mockk<PlayerInventory>(relaxed = true)
            slots.install(inventory)
            every { inventory.maxStackSize } returns 99
            every { player.uniqueId } returns id
            every { player.name } returns name
            every { player.world } returns world
            every { player.inventory } returns inventory
            every { player.hasPermission(any<String>()) } returns true
        }

        fun diamonds(): Int = slots.given[Material.DIAMOND] ?: 0
    }

    private companion object {
        const val RACE_PLAYERS = 3
        const val ROUNDS = 5
        const val KEY_CHANGES = 20
        const val CLAIMERS = 4
        const val STORAGE_SLOTS = 36
        const val PRIZE_DIAMONDS = 3
        const val LATCH_SECONDS = 10L
        val TEST_TIMEOUT = 5.minutes
        val KEY_SHORTAGES = setOf(FailureReason.NO_KEY, FailureReason.INSUFFICIENT_KEYS)

        fun crate(id: String, requiredKeys: Int) = CrateDefinition(
            id = id,
            name = id,
            type = CrateType.Unknown,
            requiredKeys = requiredKeys,
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = listOf(
                Prize(
                    id = "reward",
                    name = "Reward",
                    tier = null,
                    weight = 1,
                    broadcast = false,
                    broadcastMessage = "",
                    items = listOf(PrizeItem("DIAMOND", amount = PRIZE_DIAMONDS)),
                    commands = listOf("reward %player%"),
                    messages = emptyList(),
                ),
            ),
        )

        val CRATE = crate("astral", requiredKeys = 1)
        val DOUBLE_KEY_CRATE = crate("binary", requiredKeys = 2)
        val CRATES = listOf(CRATE, DOUBLE_KEY_CRATE).associateBy { it.id }
    }
}
