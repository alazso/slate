package so.alaz.slate.storage

import io.mockk.every
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import so.alaz.taffy.platform.ErrorReports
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
    fun `a start that cannot open the database fails with a reason on one line`() = runTest {
        Files.createDirectories(dataPath.resolve(SQLITE_FILE))
        val storage = storage()

        val failure = assertThrows<Exception> { storage.initialize() }

        val reason = TaffyStorage.startFailureReason(failure)
        assertNotNull(reason) { failure.stackTraceToString() }
        assertFalse(reason!!.contains('\n')) { reason }
        storage.shutdown()
    }

    @Test
    fun `the start failure reason joins the lines of a database failure`() {
        val refused = SQLException("Communications link failure\n\nThe last packet was sent 0 ms ago.")

        assertEquals(
            "Communications link failure The last packet was sent 0 ms ago.",
            TaffyStorage.startFailureReason(refused),
        )
        assertEquals(
            "Failed to initialize pool: Communications link failure",
            TaffyStorage.startFailureReason(
                RuntimeException("Failed to initialize pool: Communications link failure", refused),
            ),
        )
        assertEquals(
            "V1__init.sql is missing",
            TaffyStorage.startFailureReason(StorageException("V1__init.sql is missing")),
        )
    }

    @Test
    fun `the start failure reason is null for a failure that is not of the database`() {
        assertNull(TaffyStorage.startFailureReason(IllegalStateException("broken")))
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
}
