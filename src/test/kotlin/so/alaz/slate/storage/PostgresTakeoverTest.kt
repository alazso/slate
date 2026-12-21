package so.alaz.slate.storage

import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class PostgresTakeoverTest : TakeoverSuite() {
    override val versionTable: String = "slate_schema_version"

    // Restores the dump with the server's psql, with each CRLF line ending a checkout may have written read as LF.
    override fun restore(dataPath: Path): TestDatabase {
        val database = ServerTestDatabases(Dialect.POSTGRES, server).create(dataPath)
        val dump = Snapshot060.open("postgres.sql").use { it.readBytes() }.decodeToString().replace("\r\n", "\n")
        val path = "/tmp/${database.name}.sql"
        server.copyFileToContainer(Transferable.of(dump.toByteArray(Charsets.UTF_8)), path)
        val restored = server.execInContainer(
            "psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", server.username, "-d", database.name, "-f", path,
        )
        check(restored.exitCode == 0) { "psql could not restore the dump: ${restored.stderr}" }
        return database
    }

    @Test
    fun `every uuid column has the type uuid before and after the start`() = runTest {
        val expected = listOf("cooldowns", "open_log", "open_operations", "pending_prizes", "pity", "virtual_keys")
            .associateWith { "uuid" }
        assertEquals(expected, uuidColumnTypes())

        withStorage { }

        assertEquals(
            expected + ("key_deliveries" to "uuid") + ("queued_key_gives" to "uuid") + ("key_gives" to "uuid"),
            uuidColumnTypes(),
        )
    }

    private fun uuidColumnTypes(): Map<String, String> = database.connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(
                "SELECT table_name, data_type FROM information_schema.columns " +
                    "WHERE table_schema = current_schema() AND column_name = 'uuid' ORDER BY table_name",
            ).use { result ->
                buildMap {
                    while (result.next()) put(result.getString(1), result.getString(2))
                }
            }
        }
    }

    companion object {
        @Container
        @JvmField
        val server: PostgreSQLContainer<*> = DatabaseImages.postgres()
    }
}
