package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageException
import so.alaz.taffy.storage.StorageSettings

/** `/slate backup` and `/slate restore` on SQLite, through [AdminActions] and [TaffyStorage]. */
@Tag("database")
class SqliteBackupRestoreTest {
    @TempDir
    lateinit var dataPath: Path

    private val database: TestDatabase by lazy { SqliteTestDatabases.create(dataPath) }

    private val backups: Path get() = dataPath.resolve("backups")

    @Test
    fun `a backup copies the running database into backups as one complete file`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 9)
            storage.upsertCrateAnchor("alpha", "minecraft:overworld", 1, 64, 1)

            val copy = (AdminActions.backup(storage) as AdminActions.BackupResult.Created).file

            assertEquals(backups, copy.parent)
            assertTrue(copy.name.matches(Regex("""manual-admin-\d{8}-\d{6}\.db"""))) { copy.name }
            assertEquals(listOf(copy.name), backups.listDirectoryEntries().map { it.name })
            assertEquals(database.rows(), rowsOf(copy))
        }
    }

    @Test
    fun `a backup taken during an opening holds the key debit of that opening and none of its later writes`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 5)
            val operation = storage.createOrGetOpenOperation(
                OpenOperationCreate(
                    operationId = "op-1",
                    requestId = null,
                    uuid = ALEX,
                    crateId = "alpha",
                    keyType = KeyType.Virtual,
                ),
            )
            val opening = launch {
                assertTrue(storage.tryConsumeVirtualKeys(ALEX, "alpha", 1))
                storage.updateOpenOperation(operation.operationId, OpenOperationState.KEY_CONSUMED)
            }
            testScheduler.runCurrent()

            val copy = storage.backup(AdminActions.BACKUP_LABEL)
            opening.join()

            assertEquals(listOf("4"), column(copy, "SELECT amount FROM virtual_keys WHERE crate_id = 'alpha'"))
            assertEquals(listOf("CREATED"), column(copy, "SELECT state FROM open_operations WHERE operation_id = 'op-1'"))
            assertEquals(OpenOperationState.KEY_CONSUMED, storage.listRecentOpenOperations(1).single().state)
        }
    }

    @Test
    fun `a restore puts the backup in place, and reads through the restarted storage and a later start show it`() = runTest {
        val restoredAnchor = CrateAnchor("alpha", "minecraft:overworld", 1, 64, 1)
        withStorage { storage ->
            val anchors = AnchorService(storage)
            val pity = StorageBackedPityTracker(storage)
            storage.setVirtualKeys(ALEX, "alpha", 9)
            pity.reset(ALEX, "alpha")
            pity.increment(ALEX, "alpha")
            storage.upsertCrateAnchor("alpha", "minecraft:overworld", 1, 64, 1)
            val copy = storage.backup(AdminActions.BACKUP_LABEL)
            storage.setVirtualKeys(ALEX, "alpha", 2)
            pity.increment(ALEX, "alpha")
            storage.upsertCrateAnchor("beta", "minecraft:overworld", 5, 64, 5)
            storage.addPendingPrize(ALEX, "alpha", "diamond_pack")

            val result = AdminActions.restore(storage, copy, anchors, null)

            val previous = (result as RestoreResult.Restored).previous
            assertEquals(backups, previous.parent)
            assertTrue(previous.name.matches(Regex("""manual-pre-restore-\d{8}-\d{6}\.db"""))) { previous.name }
            assertEquals(listOf("2"), column(previous, "SELECT amount FROM virtual_keys WHERE crate_id = 'alpha'"))
            assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
            assertEquals(1, pity.current(ALEX, "alpha"))
            assertEquals(listOf(restoredAnchor), anchors.allAnchors())
            assertEquals(emptyList<PendingPrize>(), storage.getPendingPrizes(ALEX))
            assertTrue(storage.diagnostics().any { it.plain().startsWith("State: open") }) { storage.diagnostics().toString() }
            assertFalse(Files.exists(dataPath.resolve("$SQLITE_FILE.restoring")))

            storage.setVirtualKeys(ALEX, "alpha", 11)
        }

        withStorage { storage ->
            assertEquals(11, storage.getVirtualKeys(ALEX, "alpha"))
            assertEquals(listOf(restoredAnchor), storage.listCrateAnchors())
            assertEquals(emptyList<PendingPrize>(), storage.getPendingPrizes(ALEX))
        }
    }

    @Test
    fun `a restore of a slate db bak file of 0_6_0 takes it over, and so does a restore of the data copy it leaves`() =
        runTest {
            Files.createDirectories(backups)
            val legacy = backups.resolve("slate-1747569600.db.bak")
            Snapshot060.open(SQLITE_FILE).use { Files.copy(it, legacy) }
            withStorage { storage ->
                storage.setVirtualKeys(ALEX, "legendary", 1)
                val accepted = BackupFiles.choose(backups, legacy.name)
                assertEquals(BackupFiles.Choice.Accepted(legacy), accepted)

                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, legacy, null, null))
                assertSnapshotValues(storage)

                val dataCopy = BackupFiles.names(backups).single { it.startsWith("data-") }
                storage.setVirtualKeys(ALEX, "legendary", 1)
                val chosen = BackupFiles.choose(backups, dataCopy) as BackupFiles.Choice.Accepted

                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))
                assertSnapshotValues(storage)
            }
        }

    @Test
    fun `a restore of a database the start refuses leaves storage running on the database as it was`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 9)
            val copy = storage.backup(AdminActions.BACKUP_LABEL)
            DriverManager.getConnection("jdbc:sqlite:${copy.toAbsolutePath()}").use { connection ->
                connection.createStatement().use {
                    it.execute(
                        "INSERT INTO schema_version (version, name, checksum, statements_done, applied_at) " +
                            "VALUES (99, 'future', '${"0".repeat(64)}', 1, 0)",
                    )
                }
            }
            storage.setVirtualKeys(ALEX, "alpha", 4)

            val result = AdminActions.restore(storage, copy, null, null)

            val failure = (result as RestoreResult.NotRestored).failure
            assertInstanceOf(StorageException::class.java, failure)
            assertTrue(failure.message!!.contains("newer version")) { failure.message }
            assertEquals(4, storage.getVirtualKeys(ALEX, "alpha"))
            storage.setVirtualKeys(ALEX, "alpha", 5)
            assertEquals(5, storage.getVirtualKeys(ALEX, "alpha"))
            assertFalse(Files.exists(dataPath.resolve("$SQLITE_FILE.restoring")))
        }
    }

    @Test
    fun `database work called while a restore runs does not fail`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 9)
            val copy = storage.backup(AdminActions.BACKUP_LABEL)

            val restore = async(Dispatchers.IO) { storage.restore(copy) }
            var calls = 0
            while (restore.isActive || calls == 0) {
                storage.getVirtualKeys(ALEX, "alpha")
                storage.addVirtualKeys(BLAKE, "beta", 1)
                calls++
            }

            assertInstanceOf(RestoreResult.Restored::class.java, restore.await())
            storage.setVirtualKeys(ALEX, "alpha", 3)
            assertEquals(3, storage.getVirtualKeys(ALEX, "alpha"))
        }
    }

    @Test
    fun `a read called while a restore copies the database runs without waiting for the restore`() = runTest {
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 9)
            val copy = storage.backup(AdminActions.BACKUP_LABEL)
            storage.setVirtualKeys(ALEX, "alpha", 2)

            val (restore, queued) = withRestoreCopying(storage, copy) {
                val read = withContext(Dispatchers.IO) { withTimeout(WAIT) { storage.getVirtualKeys(ALEX, "alpha") } }
                assertEquals(2, read)
                assertEquals(2, withContext(TaffyStorage.NoRestoreWait) { storage.getVirtualKeys(ALEX, "alpha") })
                val write = runCatching {
                    withContext(TaffyStorage.NoRestoreWait) { storage.addVirtualKeys(ALEX, "alpha", 1) }
                }.exceptionOrNull()
                assertInstanceOf(TaffyStorage.RestoreRunningException::class.java, write)
            }

            assertInstanceOf(RestoreResult.Restored::class.java, restore.await())
            queued.join()
            assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
            assertEquals(0, storage.getVirtualKeys(BLAKE, "beta"))
        }
    }

    @Test
    fun `a restore that Slate disables before it replaces the database leaves the database as it was`() = runTest {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        storage.initialize()
        storage.setVirtualKeys(ALEX, "alpha", 9)
        val copy = storage.backup(AdminActions.BACKUP_LABEL)
        storage.setVirtualKeys(ALEX, "alpha", 2)

        var shutdown: Job? = null
        val (restore, queued) = withRestoreCopying(storage, copy) {
            shutdown = launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) { storage.shutdown() }
        }

        val failure = (restore.await() as RestoreResult.Stopped).failure
        checkNotNull(shutdown).join()
        queued.join()
        assertTrue(failure.message!!.contains("before the database was replaced")) { failure.message }
        assertFalse(Files.exists(dataPath.resolve("$SQLITE_FILE.restoring")))
        withStorage {
            assertEquals(2, it.getVirtualKeys(ALEX, "alpha"))
            assertEquals(1, it.getVirtualKeys(BLAKE, "beta"))
        }
    }

    @Test
    fun `backup and restore refuse to run on a database server`() = runTest {
        val settings = StorageSettings.server(
            Dialect.POSTGRES,
            StorageSettings.Server.of("localhost", 5432, "slate", "slate", "", StorageSettings.SslMode.DISABLE),
        )
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings)

        assertEquals(AdminActions.BackupResult.ServerDatabase("PostgreSQL"), AdminActions.backup(storage))
        val refused = runCatching { storage.restore(dataPath.resolve("backups/slate-1.db.bak")) }.exceptionOrNull()
        assertInstanceOf(IllegalStateException::class.java, refused)
        assertFalse(Files.exists(backups))
    }

    private suspend fun assertSnapshotValues(storage: TaffyStorage) {
        Snapshot060.VIRTUAL_KEYS.forEach { (key, amount) ->
            assertEquals(amount, storage.getVirtualKeys(key.first, key.second))
        }
        assertEquals(Snapshot060.ANCHORS, storage.listCrateAnchors())
    }

    /**
     * Restores [copy] on [storage] while a connection of its own holds the write lock of the database file, and runs
     * [block] once the restore holds writes. A write queued before the restore holds the writer thread until the lock
     * is let go after [block], so the restore is still copying the database while [block] runs.
     *
     * @return the restore, and the queued write, which adds 1 to the keys of [BLAKE] for `beta`
     */
    private suspend fun TestScope.withRestoreCopying(
        storage: TaffyStorage,
        copy: Path,
        block: suspend () -> Unit,
    ): Pair<Deferred<RestoreResult>, Job> {
        val lock = database.connect()
        lock.createStatement().use { it.execute("BEGIN IMMEDIATE") }
        try {
            val queued = launch { storage.addVirtualKeys(BLAKE, "beta", 1) }
            testScheduler.runCurrent()
            val restore = async(Dispatchers.IO) { storage.restore(copy) }
            withContext(Dispatchers.IO) {
                withTimeout(WAIT) {
                    while (!storage.restoreHoldsWrites) {
                        check(restore.isActive) { "the restore ended before it held writes" }
                        delay(5)
                    }
                }
            }
            block()
            assertTrue(restore.isActive)
            return restore to queued
        } finally {
            lock.use { connection -> connection.createStatement().use { it.execute("COMMIT") } }
        }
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

    private fun rowsOf(file: Path): Map<String, List<List<String>>> =
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { it.rows(Dialect.SQLITE) }

    private fun column(file: Path, sql: String): List<String> =
        DriverManager.getConnection("jdbc:sqlite:${file.toAbsolutePath()}").use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    buildList { while (result.next()) add(result.getString(1)) }
                }
            }
        }

    private companion object {
        /** Far below the 5 second busy timeout of the writer connection, which the queued write waits within. */
        val WAIT = 3.seconds

        val ALEX: UUID = UUID.fromString("6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b")
        val BLAKE: UUID = UUID.fromString("d2e3f4a5-b6c7-4d8e-9f01-23456789abcd")
    }
}
