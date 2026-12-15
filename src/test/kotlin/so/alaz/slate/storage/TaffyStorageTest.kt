package so.alaz.slate.storage

import io.mockk.every
import java.net.ServerSocket
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageException
import so.alaz.taffy.storage.StorageSettings

@Tag("database")
class TaffyStorageTest {
    @TempDir
    lateinit var dataPath: Path

    private fun storage(plugin: Plugin = storagePlugin(dataPath)) =
        TaffyStorage(plugin, ErrorReports(), StorageSettings.sqlite(SQLITE_FILE))

    @Test
    fun `shutdown without a start does nothing`() = runTest {
        storage().shutdown()
    }

    @Test
    fun `work before the start fails`() = runTest {
        assertThrows<IllegalStateException> { storage().getVirtualKeys(UUID.randomUUID(), "alpha") }
    }

    @Test
    fun `a start that cannot read its migrations fails with the storage exception`() = runTest {
        val plugin = storagePlugin(dataPath)
        every { plugin.getResource(any()) } returns null
        val storage = storage(plugin)

        val failure = assertThrows<StorageException> { storage.initialize() }

        assertTrue(failure.message!!.contains("V1__init.sql")) { failure.message }
        storage.shutdown()
    }

    @Test
    fun `a start against an unreachable mysql server names neither the host, the user nor the password`() = runTest {
        assertUnreachableStartHidesServerValues(Dialect.MYSQL)
    }

    @Test
    fun `a start against an unreachable mariadb server names neither the host, the user nor the password`() = runTest {
        assertUnreachableStartHidesServerValues(Dialect.MARIADB)
    }

    @Test
    fun `a start against an unreachable postgresql server names neither the host, the user nor the password`() =
        runTest {
            assertUnreachableStartHidesServerValues(Dialect.POSTGRES)
        }

    @Test
    fun `a failure of the database or its settings is a database failure`() {
        val refused = SQLException("Communications link failure")

        assertTrue(TaffyStorage.isDatabaseFailure(refused))
        assertTrue(TaffyStorage.isDatabaseFailure(RuntimeException("Failed to initialize pool", refused)))
        assertTrue(TaffyStorage.isDatabaseFailure(StorageException("V1__init.sql is missing")))
    }

    @Test
    fun `any other failure is not a database failure`() {
        assertFalse(TaffyStorage.isDatabaseFailure(IllegalStateException("broken")))
    }

    @Test
    fun `diagnostics before the start give the not started line`() {
        assertEquals(listOf("State: not started"), storage().diagnostics().map { it.plain() })
    }

    @Test
    fun `a write whose coroutine is cancelled while it runs commits and returns its result`() = runTest {
        val storage = storage()
        storage.initialize()
        try {
            val playerId = UUID.randomUUID()
            storage.setVirtualKeys(playerId, "alpha", 2)
            var consumed: Boolean? = null

            val job = launch { consumed = storage.tryConsumeVirtualKeys(playerId, "alpha", 1) }
            testScheduler.runCurrent()
            job.cancel()
            job.join()

            assertEquals(true, consumed)
            assertEquals(1, storage.getVirtualKeys(playerId, "alpha"))
        } finally {
            storage.shutdown()
        }
    }

    /**
     * Starts storage on [dialect] at `localhost` on a port nothing listens on, and checks that the start fails with
     * one `State` line that holds neither the host, the user nor the password.
     */
    private suspend fun assertUnreachableStartHidesServerValues(dialect: Dialect) {
        val port = ServerSocket(0).use { it.localPort }
        val user = "slate_owner"
        val password = "owner-secret-42"
        val settings = StorageSettings.server(
            dialect,
            StorageSettings.Server.of("localhost", port, "slate", user, password, StorageSettings.SslMode.DISABLE),
        )
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings)

        val failure = assertThrows<Exception> { storage.initialize() }

        assertTrue(TaffyStorage.isDatabaseFailure(failure)) { failure.stackTraceToString() }
        val line = storage.diagnostics().single().plain()
        assertTrue(line.startsWith("State: failed to start: ")) { line }
        assertFalse(line.contains("localhost", ignoreCase = true)) { line }
        assertFalse(line.contains(user)) { line }
        assertFalse(line.contains(password)) { line }
        storage.shutdown()
    }
}
