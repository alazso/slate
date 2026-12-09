package so.alaz.slate.storage

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.nio.file.Files
import java.util.UUID
import javax.sql.DataSource
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MigrationUpgradeTest {
    private val tempDir = Files.createTempDirectory("slate-migration-upgrade-test")
    private val dbPath = tempDir.resolve("slate.db")

    @AfterEach
    fun cleanup() {
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `fresh database records schema version 7`() {
        dataSource().use { ds ->
            MigrationRunner.runMigrations(ds, Dialect.Sqlite)
            assertEquals(7, maxVersion(ds))
        }
    }

    @Test
    fun `database at version 7 with currency rows starts cleanly`() = runTest {
        dataSource().use { ds ->
            MigrationRunner.runMigrations(ds, Dialect.Sqlite)
            ds.connection.use { connection ->
                connection.createStatement().use {
                    it.executeUpdate(
                        "INSERT INTO slate_currency_balances(account_type, account_id, currency_id, balance, updated_at) " +
                            "VALUES ('PLAYER', 'p1', 'coins', '500', 0)",
                    )
                }
                connection.commit()
            }
        }

        val storage = ExposedStorage(dataSource(), Dialect.Sqlite)
        try {
            storage.initialize()
            val playerId = UUID.randomUUID()
            storage.setVirtualKeys(playerId, "demo", 3)
            assertEquals(3, storage.getVirtualKeys(playerId, "demo"))
        } finally {
            storage.shutdown()
        }

        dataSource().use { ds ->
            assertEquals(7, maxVersion(ds))
            assertEquals(7, versionRowCount(ds))
            val tables = tableNames(ds)
            assertTrue("slate_currency_balances" in tables)
            assertTrue("slate_currency_transactions" in tables)
        }
    }

    private fun dataSource(): HikariDataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = "jdbc:sqlite:${dbPath.toAbsolutePath()}"
            driverClassName = "org.sqlite.JDBC"
            maximumPoolSize = 1
            isAutoCommit = false
        },
    )

    private fun maxVersion(ds: DataSource): Int = ds.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT MAX(version) FROM slate_schema_version").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun versionRowCount(ds: DataSource): Int = ds.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM slate_schema_version").use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

    private fun tableNames(ds: DataSource): Set<String> = ds.connection.use { connection ->
        val names = mutableSetOf<String>()
        connection.metaData.getTables(null, null, "%", arrayOf("TABLE")).use { rs ->
            while (rs.next()) {
                names += rs.getString("TABLE_NAME").lowercase()
            }
        }
        names
    }
}
