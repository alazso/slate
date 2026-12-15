package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.key.KeyType
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.StorageSettings

@Tag("database")
class SqliteMigrationTest {
    @TempDir
    lateinit var dataPath: Path

    private val dbPath: Path get() = dataPath.resolve(SQLITE_FILE)

    @Test
    fun `a fresh database records migrations 1 to 7 by name`() = runTest {
        start().shutdown()

        assertEquals(
            TaffyStorage.MIGRATIONS.map { it.version() to it.name() },
            connect().use { it.appliedMigrations() },
        )
    }

    @Test
    fun `a database at version 7 with currency rows starts again without a migration and keeps its data`() = runTest {
        val playerId = UUID.randomUUID()
        start().apply {
            setVirtualKeys(playerId, "demo", 3)
            shutdown()
        }
        connect().use { connection ->
            connection.createStatement().use {
                it.executeUpdate(
                    "INSERT INTO slate_currency_balances(account_type, account_id, currency_id, balance, updated_at) " +
                        "VALUES ('PLAYER', 'p1', 'coins', '500', 0)",
                )
            }
        }
        val applied = connect().use { it.versionRows() }

        start().apply {
            assertEquals(3, getVirtualKeys(playerId, "demo"))
            shutdown()
        }

        connect().use { connection ->
            assertEquals(applied, connection.versionRows())
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT balance FROM slate_currency_balances WHERE account_id = 'p1'").use {
                    assertTrue(it.next())
                    assertEquals("500", it.getString(1))
                }
            }
        }
        assertFalse(Files.exists(dataPath.resolve("backups")))
    }

    @Test
    fun `migration recovers when V001 ran without later tables`() = runTest {
        createPartiallyMigratedV1Database()
        val playerId = UUID.randomUUID()
        val crateId = "legendary"
        val openAt = Instant.parse("2026-01-01T00:00:00Z")

        val storage = start()
        try {
            assertTrue(Files.list(dataPath.resolve("backups")).use { files -> files.count() } == 1L)
            assertEquals(0, storage.getPityCount(playerId, crateId))
            assertEquals(null, storage.getCooldown(playerId, crateId))

            storage.setPityCount(playerId, crateId, 2)
            storage.setCooldown(playerId, crateId, openAt)
            storage.addPendingPrize(playerId, crateId, "diamond_pack")
            storage.logOpen(playerId, crateId, "diamond_pack", "Diamond Pack", KeyType.Virtual)

            assertEquals(2, storage.getPityCount(playerId, crateId))
            assertEquals(openAt, storage.getCooldown(playerId, crateId))
            assertEquals(1, storage.getPendingPrizes(playerId).size)
            assertEquals(1, storage.countOpens(playerId, crateId))
        } finally {
            storage.shutdown()
        }
    }

    private suspend fun start(): TaffyStorage =
        TaffyStorage(storagePlugin(dataPath), ErrorReports(), StorageSettings.sqlite(SQLITE_FILE)).apply { initialize() }

    private fun connect(): Connection = DriverManager.getConnection("jdbc:sqlite:${dbPath.toAbsolutePath()}")

    private fun Connection.appliedMigrations(): List<Pair<Int, String>> = createStatement().use { statement ->
        statement.executeQuery("SELECT version, name FROM schema_version ORDER BY version").use { result ->
            buildList {
                while (result.next()) add(result.getInt(1) to result.getString(2))
            }
        }
    }

    private fun Connection.versionRows(): List<List<String?>> = createStatement().use { statement ->
        statement.executeQuery("SELECT version, name, checksum, applied_at FROM schema_version ORDER BY version").use {
            buildList {
                while (it.next()) add((1..4).map { column -> it.getString(column) })
            }
        }
    }

    private fun createPartiallyMigratedV1Database() {
        connect().use { connection ->
            connection.autoCommit = false
            connection.createStatement().use {
                it.execute(
                    """
                    CREATE TABLE IF NOT EXISTS slate_schema_version (
                        version INTEGER PRIMARY KEY,
                        applied_at TIMESTAMP NOT NULL
                    )
                    """.trimIndent()
                )
                it.execute(
                    """
                    CREATE TABLE IF NOT EXISTS virtual_keys (
                        uuid TEXT NOT NULL,
                        crate_id TEXT NOT NULL,
                        amount INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (uuid, crate_id)
                    )
                    """.trimIndent()
                )
                it.execute("INSERT INTO slate_schema_version(version, applied_at) VALUES (1, CURRENT_TIMESTAMP)")
            }
            connection.commit()
        }
    }
}
