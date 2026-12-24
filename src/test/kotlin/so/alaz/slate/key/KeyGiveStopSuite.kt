package so.alaz.slate.key

import io.mockk.clearAllMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.runTest
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.ReceiptFilter
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.StorageService
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.TestDatabase
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.slate.storage.storagePlugin
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Storage
import so.alaz.taffy.test.FaultyDataSource

/**
 * Stops a physical key give with a store transaction to an online player after each statement it runs, on a new
 * database [databases] makes for each run, then starts again, lets the player join, and runs the store's give again
 * with the same transaction id. A stop is a kill through [FaultyDataSource]: from then on no statement runs and no key
 * moves, as when the server process dies. The player ends with the keys of the give exactly once, given before the
 * stop, on the join, or by the store's retry.
 */
@Tag("database")
abstract class KeyGiveStopSuite {
    @TempDir
    lateinit var root: Path

    protected abstract fun databases(): TestDatabaseSource

    private val runs = AtomicInteger()
    private val crate = mockk<CrateDefinition> {
        every { id } returns "alpha"
        every { name } returns "Alpha"
    }

    @BeforeEach
    fun quietLog() {
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, ErrorReports())
    }

    @AfterEach
    fun restoreLog() {
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports())
        clearAllMocks()
    }

    @Test
    fun `a give whose player's thread takes no task, stopped after each statement, gives its keys once`() = runTest(timeout = TEST_TIMEOUT) {
        endingsAtEachStatement(Scenario.UNAVAILABLE).forEach { ending ->
            assertEquals(AMOUNT, ending.keys, ending.toString())
            assertEquals(0, ending.heldRows, ending.toString())
        }
    }

    @Test
    fun `a give whose item plugin is still loading, stopped after each statement, gives its keys once`() = runTest(timeout = TEST_TIMEOUT) {
        endingsAtEachStatement(Scenario.LOADING).forEach { ending ->
            assertEquals(AMOUNT, ending.keys, ending.toString())
            assertEquals(0, ending.heldRows, ending.toString())
        }
    }

    @Test
    fun `a give to an online player, stopped after each statement, gives its keys once`() = runTest(timeout = TEST_TIMEOUT) {
        endingsAtEachStatement(Scenario.ONLINE).forEach { ending ->
            assertEquals(AMOUNT, ending.keys, ending.toString())
        }
    }

    @Test
    fun `a give whose player leaves after the key was built, stopped after each statement, never gives twice`() = runTest(timeout = TEST_TIMEOUT) {
        endingsAtEachStatement(Scenario.LEAVES).forEach { ending ->
            assertTrue(
                ending.keys == AMOUNT || (ending.keys == 0 && ending.heldRows == 1),
                "the keys are given once or the give is listed as held for staff: $ending",
            )
        }
    }

    /** Runs [scenario] once without a stop, then once stopped after each statement that run made. */
    private suspend fun endingsAtEachStatement(scenario: Scenario): List<Ending> {
        val full = give(scenario, killAfter = null)
        assertEquals(Ending(scenario, null, killed = false, keys = AMOUNT, heldRows = 0, statements = full.statements), full)
        assertTrue(full.statements > 0, full.toString())
        return (0 until full.statements).map { n -> give(scenario, killAfter = n) }
    }

    /**
     * Gives [AMOUNT] physical keys with a store transaction in [scenario] on a new database whose connection dies
     * after [killAfter] statements of the give, or never when it is null. Then starts again with the player online
     * and able to take keys, delivers the player's queued gives as a join does, and runs the give again.
     */
    private suspend fun give(scenario: Scenario, killAfter: Int?): Ending {
        val dir = Files.createDirectories(root.resolve("run-${runs.incrementAndGet()}"))
        val database = databases().create(dir)
        withStorage(dir, database) { }
        val world = World()
        val faulty = database.faultyDataSource()
        world.faulty = faulty
        val storage = TaffyStorage(
            storagePlugin(dir),
            ErrorReports(),
            database.settings,
            open = { plugin, errors, _, clock ->
                CompletableFuture.completedFuture(Storage.over(plugin, errors, database.dialect, faulty, "", clock))
            },
        )
        storage.initialize()
        world.scenario = scenario
        val gives = keyGives(storage, world)
        val before = faulty.faults().statements()
        killAfter?.let { faulty.faults().killAfter(it) }
        runCatching { gives.givePhysical(world.player, crate, AMOUNT, silent = true, KeyGiveSource.STORE, DELIVERY) }
        gives.close(WAIT)
        val statements = faulty.faults().statements() - before
        val killed = faulty.faults().dead()
        runCatching { storage.shutdown() }

        world.scenario = Scenario.ONLINE
        world.faulty = null
        return withStorage(dir, database) { restarted ->
            val again = keyGives(restarted, world)
            again.deliverQueued(world.player)
            assertEquals(0, again.close(WAIT))
            runCatching { again.givePhysical(world.player, crate, AMOUNT, silent = true, KeyGiveSource.STORE, DELIVERY) }
            assertEquals(false, restarted.hasQueuedKeyGives(PLAYER_ID), "a queued give is left undelivered")
            Ending(
                scenario,
                killAfter,
                killed,
                keys = world.keys.get(),
                heldRows = restarted.listHeldKeyGives(10, Instant.now().plusSeconds(60)).size,
                statements = statements,
            ).also { ending ->
                if (ending.keys > 0) {
                    assertTrue(restarted.listKeyGives(ReceiptFilter(uuid = PLAYER_ID), 0, 10).total <= 2, ending.toString())
                }
            }
        }
    }

    private fun keyGives(storage: StorageService, world: World) = KeyGives(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        keyService = world.keyService,
        storage = storage,
        identity = ServerIdentity("server-a"),
        crates = { id -> crate.takeIf { id == "alpha" } },
        onlinePlayer = { id -> world.player.takeIf { id == PLAYER_ID } },
        onlinePlayers = { listOf(world.player) },
        inventoryFull = { InventoryFull.DROP },
        loading = { world.scenario == Scenario.LOADING },
        buildKey = { _, _ -> world.build() },
        notify = { _, _, _ -> },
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

    /** How the player's thread and the key's item plugin behave while the give runs. */
    private enum class Scenario {
        /** The player's thread takes every task and the key is built. */
        ONLINE,

        /** The player's thread takes no task. */
        UNAVAILABLE,

        /** The key's item plugin is still loading its items. */
        LOADING,

        /** The key is built, and the player's thread takes no task after that. */
        LEAVES,
    }

    /** The player and the keys it holds, which a kill stops from changing. */
    private inner class World {
        @Volatile
        var scenario = Scenario.ONLINE

        @Volatile
        var faulty: FaultyDataSource? = null

        val keys = AtomicInteger()
        private val loader = mockk<so.alaz.taffy.hooks.CustomItemPlugin>(relaxed = true)

        val player = mockk<Player> {
            every { uniqueId } returns PLAYER_ID
            every { name } returns "Buyer"
        }

        val keyService = mockk<KeyService>().also { service ->
            coEvery { service.deliverPhysicalKeys(any(), any(), any(), any()) } coAnswers {
                if (faulty?.faults()?.dead() == true) throw IllegalStateException("the process is dead")
                when (scenario) {
                    Scenario.UNAVAILABLE, Scenario.LEAVES -> throw EntityUnavailableException(PLAYER_ID)
                    Scenario.LOADING -> throw ItemPluginLoadingException(loader, "loading")
                    Scenario.ONLINE -> {
                        val amount = thirdArg<Int>()
                        keys.addAndGet(amount)
                        PhysicalKeyDelivery(amount, 0, 0)
                    }
                }
            }
        }

        fun build() {
            when (scenario) {
                Scenario.UNAVAILABLE -> throw EntityUnavailableException(PLAYER_ID)
                Scenario.LOADING -> throw ItemPluginLoadingException(loader, "loading")
                Scenario.ONLINE, Scenario.LEAVES -> Unit
            }
        }
    }

    private data class Ending(
        val scenario: Scenario,
        val killAfter: Int?,
        val killed: Boolean,
        val keys: Int,
        val heldRows: Int,
        val statements: Int,
    )

    private companion object {
        const val AMOUNT = 2
        val PLAYER_ID: UUID = UUID.randomUUID()
        val DELIVERY = KeyDelivery("tbx-stop", PLAYER_ID, "alpha", AMOUNT, KeyType.Physical)
        val WAIT: Duration = Duration.ofSeconds(10)
        val TEST_TIMEOUT = 10.minutes
    }
}
