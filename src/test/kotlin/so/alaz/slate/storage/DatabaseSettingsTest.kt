package so.alaz.slate.storage

import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.config.DatabaseConfig
import so.alaz.slate.config.DatabaseSslMode
import so.alaz.slate.config.DatabaseType
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

class DatabaseSettingsTest {
    @Test
    fun `sqlite keeps its data in slate db`() {
        assertEquals(StorageSettings.sqlite("slate.db"), DatabaseConfig().toStorageSettings())
    }

    @Test
    fun `sqlite ignores the server keys`() {
        val config = DatabaseConfig(host = "db host;", port = -1, poolSize = 0, asyncThreads = 5)

        assertEquals(StorageSettings.sqlite("slate.db"), config.toStorageSettings())
    }

    @Test
    fun `postgres connects with the configured server and pool`() {
        val config = DatabaseConfig(
            type = DatabaseType.POSTGRES,
            host = "db.example.net",
            port = 5433,
            name = "crates",
            user = "slate",
            password = "secret",
            poolSize = 6,
            connectionTimeout = 2_500.milliseconds,
        )

        val expected = StorageSettings.server(
            Dialect.POSTGRES,
            StorageSettings.Server.of("db.example.net", 5433, "crates", "slate", "secret", StorageSettings.SslMode.PREFER),
        ).pool(StorageSettings.Pool.of(6).connectionTimeout(Duration.ofMillis(2_500))).asyncThreads(2)
        assertEquals(expected, config.toStorageSettings())
    }

    @Test
    fun `mysql and mariadb connect with the configured server, ssl mode, pool and threads`() {
        for ((type, dialect) in listOf(DatabaseType.MYSQL to Dialect.MYSQL, DatabaseType.MARIADB to Dialect.MARIADB)) {
            val config = DatabaseConfig(
                type = type,
                host = "10.0.0.7",
                port = 3307,
                name = "network",
                user = "crates",
                password = "secret",
                sslMode = DatabaseSslMode.VERIFY_FULL,
                poolSize = 8,
                connectionTimeout = 5_000.milliseconds,
                asyncThreads = 4,
            )

            val expected = StorageSettings.server(
                dialect,
                StorageSettings.Server.of("10.0.0.7", 3307, "network", "crates", "secret", StorageSettings.SslMode.VERIFY_FULL),
            ).pool(StorageSettings.Pool.of(8).connectionTimeout(Duration.ofMillis(5_000))).asyncThreads(4)
            assertEquals(expected, config.toStorageSettings(), type.id)
        }
    }

    @Test
    fun `a port of 0 connects to the default port of the type`() {
        val ports = listOf(DatabaseType.MYSQL, DatabaseType.MARIADB, DatabaseType.POSTGRES)
            .associate { it.id to DatabaseConfig(type = it, port = 0).toStorageSettings().server()!!.port() }

        assertEquals(mapOf("mysql" to 3306, "mariadb" to 3306, "postgresql" to 5432), ports)
    }

    @Test
    fun `every ssl mode reaches Taffy as the mode of the same name`() {
        val modes = DatabaseSslMode.entries.associateWith {
            DatabaseConfig(type = DatabaseType.MYSQL, sslMode = it).toStorageSettings().server()!!.sslMode()
        }

        assertEquals(
            mapOf(
                DatabaseSslMode.DISABLE to StorageSettings.SslMode.DISABLE,
                DatabaseSslMode.PREFER to StorageSettings.SslMode.PREFER,
                DatabaseSslMode.TRUST to StorageSettings.SslMode.TRUST,
                DatabaseSslMode.VERIFY_FULL to StorageSettings.SslMode.VERIFY_FULL,
            ),
            modes,
        )
    }

    @Test
    fun `as many database threads as pooled connections are accepted`() {
        val settings = DatabaseConfig(type = DatabaseType.POSTGRES, poolSize = 1, asyncThreads = 1).toStorageSettings()

        assertEquals(1, settings.asyncThreads())
        assertEquals(1, settings.pool().maxSize())
    }

    @Test
    fun `more database threads than pooled connections are refused with both keys named`() {
        val failure = assertThrows<IllegalArgumentException> {
            DatabaseConfig(type = DatabaseType.MARIADB, poolSize = 1, asyncThreads = 2).toStorageSettings()
        }

        assertTrue(failure.message!!.contains("database.async-threads")) { failure.message }
        assertTrue(failure.message!!.contains("database.pool-size")) { failure.message }
    }

    @Test
    fun `a host Taffy refuses is refused`() {
        assertThrows<IllegalArgumentException> {
            DatabaseConfig(type = DatabaseType.POSTGRES, host = "db host;").toStorageSettings()
        }
    }
}
