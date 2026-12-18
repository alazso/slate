package so.alaz.slate.storage

import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.test.runTest
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.containers.MariaDBContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.slate.config.ConfigManager
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

/**
 * Starts storage from nothing but a `config.yml` in the data folder: the shipped file for SQLite, and the shipped
 * file with the owner's `database` values for a server, read by [ConfigManager] and turned into settings by
 * [toStorageSettings].
 */
@Tag("database")
@Tag("container")
@Testcontainers
class ConfigYmlStartTest {
    @TempDir
    lateinit var dataPath: Path

    @Test
    fun `sqlite starts from the shipped config yml`() = runTest {
        val settings = loadSettings()

        assertEquals(StorageSettings.sqlite(SQLITE_FILE), settings)
        startsAndStores(settings, SqliteTestDatabases.create(dataPath))
        assertTrue(Files.isRegularFile(dataPath.resolve(SQLITE_FILE)))
    }

    @Test
    fun `mysql starts from config yml`() = runTest {
        startsOnServer("mysql", Dialect.MYSQL, mysql)
    }

    @Test
    fun `mariadb starts from config yml`() = runTest {
        startsOnServer("mariadb", Dialect.MARIADB, mariadb)
    }

    @Test
    fun `postgresql starts from config yml`() = runTest {
        startsOnServer("postgresql", Dialect.POSTGRES, postgres)
    }

    @Test
    fun `postgres, the type name of 0_6_0, starts on postgresql`() = runTest {
        startsOnServer("postgres", Dialect.POSTGRES, postgres)
    }

    /**
     * Writes the shipped `config.yml` with [type] and the server, database and user of [container], leaving
     * `ssl-mode`, the pool and the threads as shipped, then starts storage from it.
     */
    private suspend fun startsOnServer(type: String, dialect: Dialect, container: JdbcDatabaseContainer<*>) {
        val database = ServerTestDatabases(dialect, container).create(dataPath)
        val yaml = YamlConfiguration()
        yaml.loadFromString(String(shippedConfig(), Charsets.UTF_8))
        yaml.set("database.type", type)
        yaml.set("database.host", container.host)
        yaml.set("database.port", container.firstMappedPort)
        yaml.set("database.name", database.name)
        yaml.set("database.user", container.username)
        yaml.set("database.password", container.password)
        Files.writeString(dataPath.resolve("config.yml"), yaml.saveToString())

        val settings = loadSettings()

        assertEquals(dialect, settings.dialect())
        assertEquals(StorageSettings.SslMode.PREFER, settings.server()!!.sslMode())
        assertEquals(StorageSettings.Pool.of(10).connectionTimeout(Duration.ofSeconds(30)), settings.pool())
        assertEquals(2, settings.asyncThreads())
        startsAndStores(settings, database)
    }

    private fun loadSettings(): StorageSettings {
        val manager = ConfigManager(configPlugin())
        val result = manager.load()
        assertTrue(result.isValid, result.errors.toString())
        return manager.current.database.toStorageSettings()
    }

    /** Starts storage with [settings], stores a key balance and checks that [database] holds it. */
    private suspend fun startsAndStores(settings: StorageSettings, database: TestDatabase) {
        val playerId = UUID.randomUUID()
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings)
        try {
            storage.initialize()
            storage.setVirtualKeys(playerId, "legendary", 3)
            assertEquals(3, storage.getVirtualKeys(playerId, "legendary"))
        } finally {
            storage.shutdown()
        }

        assertEquals(1, database.rows().getValue("virtual_keys").size)
    }

    private fun configPlugin(): JavaPlugin {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns dataPath.toFile()
        every { plugin.logger } returns Logger.getLogger("SlateConfigTest")
        every { plugin.getResource("config.yml") } answers { shippedConfig().inputStream() }
        return plugin
    }

    private fun shippedConfig(): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream("config.yml")) { "Missing config.yml" }
            .use { it.readBytes() }

    companion object {
        @Container
        @JvmField
        val mysql: MySQLContainer<*> = DatabaseImages.mysql()

        @Container
        @JvmField
        val mariadb: MariaDBContainer<*> = DatabaseImages.mariadb()

        @Container
        @JvmField
        val postgres: PostgreSQLContainer<*> = DatabaseImages.postgres()
    }
}
