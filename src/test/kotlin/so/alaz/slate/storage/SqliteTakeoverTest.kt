package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import kotlin.io.path.listDirectoryEntries
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.storage.Dialect

class SqliteTakeoverTest : TakeoverSuite() {
    override val versionTable: String = "schema_version"

    override fun restore(dataPath: Path): TestDatabase {
        Snapshot060.open(SQLITE_FILE).use { Files.copy(it, dataPath.resolve(SQLITE_FILE)) }
        return SqliteTestDatabases.create(dataPath)
    }

    @Test
    fun `every uuid column holds 16-byte blobs before and after the start`() = runTest {
        val expected = mapOf(
            "virtual_keys" to 3,
            "pity" to 2,
            "cooldowns" to 2,
            "open_log" to 3,
            "pending_prizes" to 3,
            "open_operations" to 3,
        )
        assertEquals(expected, database.connect().use { it.uuidBlobs() })

        withStorage { }

        assertEquals(
            expected + ("key_deliveries" to 0) + ("queued_key_gives" to 0) + ("key_gives" to 0),
            database.connect().use { it.uuidBlobs() },
        )
    }

    @Test
    fun `the start copies the database into backups first, and a second start takes no copy`() = runTest {
        val before = database.rows()

        withStorage { }

        val copies = dataPath.resolve("backups").listDirectoryEntries()
        assertEquals(1, copies.size) { copies.toString() }
        val copy = copies.single()
        assertTrue(copy.fileName.toString().matches(Regex("""data-0\.7\.0-test-\d{8}-\d{6}\.db"""))) { copy.toString() }
        val copied = DriverManager.getConnection("jdbc:sqlite:${copy.toAbsolutePath()}").use { it.rows(Dialect.SQLITE) }
        assertEquals(before, copied)
        assertFalse(versionTable in copied)

        withStorage { }

        assertEquals(copies, dataPath.resolve("backups").listDirectoryEntries())
    }

    // The number of rows of each table with a uuid column, when every value in that column is a blob of 16 bytes.
    private fun Connection.uuidBlobs(): Map<String, Int> {
        val tables = database.tables().filter { table ->
            prepareStatement("SELECT name FROM pragma_table_info(?) WHERE name = 'uuid'").use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { it.next() }
            }
        }
        return tables.associateWith { table ->
            createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT COUNT(*), SUM(CASE WHEN typeof(uuid) = 'blob' AND length(uuid) = 16 THEN 1 ELSE 0 END) " +
                        "FROM $table",
                ).use { result ->
                    result.next()
                    val rows = result.getInt(1)
                    check(result.getInt(2) == rows) { "$table holds a uuid that is not a 16-byte blob" }
                    rows
                }
            }
        }
    }
}
