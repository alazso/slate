package so.alaz.slate.storage

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import org.bukkit.entity.Player
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.key.KeyType
import so.alaz.slate.placeholder.PlaceholderResolverService
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.storage.Storage
import so.alaz.taffy.storage.StorageSettings
import so.alaz.taffy.storage.Tx
import so.alaz.taffy.storage.TxWork
import so.alaz.taffy.test.CapturedLog

/**
 * Slate's storage on SQLite as taffy-storage opens it: every connection in WAL with `synchronous=FULL` and a busy
 * timeout of 5 seconds, writes on one writer thread and connection, and reads through a pool of read-only connections
 * beside it.
 */
@Tag("database")
class SqliteReadPoolTest {
    @TempDir
    lateinit var dataPath: Path

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = CapturedLog()
    private val reported = CopyOnWriteArrayList<Throwable>()
    private val errors = ErrorReports().apply { install { _, error -> reported += error } }

    /** The [Storage] the latest start of [storage] built. */
    @Volatile
    private var running: Storage? = null

    @AfterEach
    fun teardown() {
        scope.cancel()
    }

    @Test
    fun `every connection runs in WAL with full sync and the busy timeout, and reads go through read-only connections`() =
        runBlocking {
            withStorage { _, started ->
                val read = started.read(TxWork { pragmas(it) }).await()
                val written = started.async(TxWork { pragmas(it) }).await()

                assertEquals(Pragmas(journalMode = "wal", synchronous = FULL, busyTimeout = BUSY_TIMEOUT, queryOnly = true), read)
                assertEquals(Pragmas(journalMode = "wal", synchronous = FULL, busyTimeout = BUSY_TIMEOUT, queryOnly = false), written)
            }
        }

    @Test
    fun `a placeholder read completes while an opening holds the writer thread, and gives what was committed`() =
        runBlocking {
            val playerId = UUID.randomUUID()
            val player = mockk<Player> { every { uniqueId } returns playerId }
            withStorage { storage, started ->
                storage.setVirtualKeys(playerId, CRATE.id, 3)
                storage.setPityCount(playerId, CRATE.id, 1)
                storage.logOpen(playerId, CRATE.id, "gem", "Gem", KeyType.Virtual)

                val holding = CountDownLatch(1)
                val release = CountDownLatch(1)
                var holder = ""
                try {
                    // An opening's key debit in an IMMEDIATE transaction on the writer thread, not committed until released.
                    val held = started.async(
                        TxWork { tx ->
                            val debited = tx.update(DEBIT_ONE_KEY) { it.uuid(playerId).text(CRATE.id) }
                            holder = Thread.currentThread().name
                            holding.countDown()
                            check(release.await(HOLD_LIMIT_SECONDS, TimeUnit.SECONDS)) { "the held opening was never released" }
                            debited
                        },
                    )
                    assertTrue(holding.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the opening never took the writer thread" }
                    assertEquals("Slate-db-writer", holder)
                    val queued = scope.async {
                        storage.recordOpenOperation(receiptCreate("op-queued", "req-queued", playerId, CRATE.id), debitVirtualKeys = true)
                    }

                    val values = placeholdersOnceRead(resolver(storage), player)

                    assertEquals(listOf("3", "1", "1", "0", "none"), values)
                    assertFalse(held.isDone) { "the opening ended before the placeholder read" }
                    assertFalse(queued.isCompleted) { "the opening queued behind the held one ended before the placeholder read" }

                    release.countDown()
                    assertEquals(1, held.await())
                    assertNotNull(queued.await())
                } finally {
                    release.countDown()
                }

                assertEquals(listOf("1", "1", "1", "0", "key_consumed"), placeholdersOnceRead(resolver(storage), player))
            }
        }

    /**
     * Starts storage on a SQLite file in [dataPath], runs [block] with it and the [Storage] its start built, shuts it
     * down and fails when storage logged or reported [SQLITE_BUSY][isSqliteBusy].
     */
    private suspend fun withStorage(block: suspend (TaffyStorage, Storage) -> Unit) {
        val storage = TaffyStorage(
            storagePlugin(dataPath, log.logger),
            errors,
            StorageSettings.sqlite(SQLITE_FILE),
            open = { plugin, reports, settings, clock ->
                Storage.start(plugin, reports, settings, TaffyStorage.MIGRATIONS, TaffyStorage.BASELINE, clock)
                    .thenApply { it.also { started -> running = started } }
            },
        )
        try {
            storage.initialize()
            block(storage, checkNotNull(running))
        } finally {
            storage.shutdown()
        }
        assertNoSqliteBusy(log, reported)
    }

    /** A resolver of the `%slate_*%` placeholders over [storage], for the crate [CRATE] and no online player. */
    private fun resolver(storage: TaffyStorage) = PlaceholderResolverService(
        crates = { if (it == CRATE.id) CRATE else null },
        keys = KeyServiceImpl(mockk<CrateManager>(), storage, mockk<Dispatcher>()),
        storage = storage,
        anchors = AnchorService(storage),
        eligibility = CrateEligibilityService(),
        dispatcher = FakeDispatcher(),
        scope = scope,
        logger = log.logger,
        errors = errors,
        onlinePlayer = { null },
        playerByName = { null },
        playerName = { null },
    )

    /**
     * The values of [PLACEHOLDERS] for [player] from [resolver] once none is empty, which they are until their first
     * read from the database completes. Fails after [WAIT_SECONDS].
     */
    private fun placeholdersOnceRead(resolver: PlaceholderResolverService, player: Player): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (true) {
            val values = PLACEHOLDERS.map { resolver.resolve(player, it).orEmpty() }
            if (values.none { it.isEmpty() }) return values
            assertTrue(System.nanoTime() < deadline) { "the placeholders were still being read after $WAIT_SECONDS seconds: $values" }
            Thread.sleep(POLL_MILLIS)
        }
    }

    private fun pragmas(tx: Tx) = Pragmas(
        journalMode = pragma(tx, "journal_mode", "journal_mode"),
        synchronous = pragma(tx, "synchronous", "synchronous").toInt(),
        busyTimeout = pragma(tx, "busy_timeout", "timeout").toInt(),
        queryOnly = pragma(tx, "query_only", "query_only") == "1",
    )

    private fun pragma(tx: Tx, name: String, column: String): String =
        tx.queryOne("PRAGMA $name", {}, { checkNotNull(it.text(column)) }).orElseThrow()

    /** The SQLite settings of one connection. */
    private data class Pragmas(val journalMode: String, val synchronous: Int, val busyTimeout: Int, val queryOnly: Boolean)

    private companion object {
        /** `PRAGMA synchronous` of `FULL`. */
        const val FULL = 2

        /** The busy timeout of every connection, in milliseconds. */
        const val BUSY_TIMEOUT = 5_000

        const val WAIT_SECONDS = 10L
        const val HOLD_LIMIT_SECONDS = 30L
        const val POLL_MILLIS = 10L

        const val DEBIT_ONE_KEY = "UPDATE virtual_keys SET amount = amount - 1 WHERE uuid = ? AND crate_id = ? AND amount >= 1"

        /** The placeholders that read the database, in the order [placeholdersOnceRead] gives them. */
        val PLACEHOLDERS = listOf("virtual_keys:astral", "pity:astral", "opens:astral", "pending_count", "recent_operation_state")

        val CRATE = CrateDefinition(
            id = "astral",
            name = "Astral",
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
            prizes = emptyList(),
        )
    }
}
