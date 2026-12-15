package so.alaz.slate.storage

import java.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.config.DatabaseConfig
import so.alaz.slate.config.DatabaseType
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

class DatabaseSettingsTest {
    @Test
    fun `sqlite keeps its data in slate db`() {
        assertEquals(StorageSettings.sqlite("slate.db"), DatabaseConfig().toStorageSettings())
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
    fun `a pool of one connection gets one database thread`() {
        val settings = DatabaseConfig(type = DatabaseType.POSTGRES, poolSize = 1).toStorageSettings()

        assertEquals(1, settings.asyncThreads())
        assertEquals(1, settings.pool().maxSize())
    }

    @Test
    fun `a host Taffy refuses is refused`() {
        assertThrows<IllegalArgumentException> {
            DatabaseConfig(type = DatabaseType.POSTGRES, host = "db host;").toStorageSettings()
        }
    }
}
