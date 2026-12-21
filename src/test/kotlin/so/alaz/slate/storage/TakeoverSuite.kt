package so.alaz.slate.storage

import java.io.InputStream
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyType
import so.alaz.slate.storage.Snapshot060.ALEX
import so.alaz.slate.storage.Snapshot060.ANCHORS
import so.alaz.slate.storage.Snapshot060.BASELINE_TABLE
import so.alaz.slate.storage.Snapshot060.BLAKE
import so.alaz.slate.storage.Snapshot060.CASEY
import so.alaz.slate.storage.Snapshot060.COOLDOWNS
import so.alaz.slate.storage.Snapshot060.PITY
import so.alaz.slate.storage.Snapshot060.VERSION_TABLE
import so.alaz.slate.storage.Snapshot060.VIRTUAL_KEYS
import so.alaz.taffy.platform.ErrorReports

/**
 * The databases that the storage of Slate 0.6.0 wrote, under `upgrade/0.6.0/`: `slate.db` on SQLite and
 * `postgres.sql`, a `pg_dump` of a PostgreSQL 17 database. Both hold the values below, at schema version 7. The times
 * Slate 0.6.0 took from its clock differ between the two and are read from the database.
 */
object Snapshot060 {
    val ALEX: UUID = UUID.fromString("6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b")
    val BLAKE: UUID = UUID.fromString("d2e3f4a5-b6c7-4d8e-9f01-23456789abcd")
    val CASEY: UUID = UUID.fromString("80000000-0000-4000-8000-000000000001")

    /** The version table of Slate 0.6.0. */
    const val VERSION_TABLE = "slate_schema_version"

    /** The name a takeover gives [VERSION_TABLE]. */
    const val BASELINE_TABLE = "slate_schema_version_baseline"

    val VIRTUAL_KEYS: Map<Pair<UUID, String>, Int> = mapOf(
        (ALEX to "legendary") to 7,
        (ALEX to "common") to 3,
        (BLAKE to "legendary") to 12,
    )

    val PITY: Map<Pair<UUID, String>, Int> = mapOf(
        (ALEX to "legendary") to 3,
        (BLAKE to "common") to 9,
    )

    val COOLDOWNS: Map<Pair<UUID, String>, Instant> = mapOf(
        (ALEX to "legendary") to Instant.parse("2026-05-18T12:00:00Z"),
        (BLAKE to "common") to Instant.parse("2026-05-19T08:30:15.250Z"),
    )

    /** The crate anchors, oldest first. */
    val ANCHORS: List<CrateAnchor> = listOf(
        CrateAnchor(crateId = "legendary", worldKey = "minecraft:overworld", x = 10, y = 64, z = -20),
        CrateAnchor(crateId = "common", worldKey = "minecraft:the_nether", x = -5, y = 70, z = 3),
    )

    /** Opens the resource `upgrade/0.6.0/<name>` of the test resources. */
    fun open(name: String): InputStream = checkNotNull(
        Snapshot060::class.java.classLoader.getResourceAsStream("upgrade/0.6.0/$name"),
    ) { "upgrade/0.6.0/$name is missing" }
}

/**
 * [TaffyStorage] started on a database of Slate 0.6.0 from [Snapshot060], which a subclass restores, one new database
 * per test.
 */
@Tag("database")
abstract class TakeoverSuite {
    @TempDir
    lateinit var dataPath: Path

    protected lateinit var database: TestDatabase

    /** The version table of Taffy's storage on the database. */
    protected abstract val versionTable: String

    /** Makes a database that holds the snapshot of Slate 0.6.0, for a test whose plugin data folder is [dataPath]. */
    protected abstract fun restore(dataPath: Path): TestDatabase

    @BeforeEach
    fun restoreSnapshot() {
        database = restore(dataPath)
    }

    @Test
    fun `the start records migrations 1 to 7 as applied, runs the later ones and keeps the old version table as the baseline`() = runTest {
        val before = database.rows()

        withStorage { }

        assertEquals(TaffyStorage.MIGRATIONS.map { it.version() to it.name() }, appliedMigrations())
        assertEquals(before.getValue(VERSION_TABLE), database.rows()[BASELINE_TABLE])
    }

    @Test
    fun `the start keeps every row`() = runTest {
        val before = database.rows()
        assertEquals(3, before.getValue("virtual_keys").size)

        withStorage { }

        val after = database.rows()
        assertEquals(
            before - VERSION_TABLE - OPERATIONS - PENDING - OPEN_LOG,
            after - versionTable - BASELINE_TABLE - OPERATIONS - PENDING - OPEN_LOG - KEY_DELIVERIES - QUEUED_KEY_GIVES - KEY_GIVES,
        )
        assertEquals(emptyList<List<String>>(), after.getValue(KEY_DELIVERIES))
        assertEquals(emptyList<List<String>>(), after.getValue(QUEUED_KEY_GIVES))
        assertEquals(emptyList<List<String>>(), after.getValue(KEY_GIVES))
        assertEquals(before.getValue(PENDING).map { it + List(PENDING_COLUMNS) { "NULL" } }, after.getValue(PENDING))
        assertEquals(before.getValue(OPEN_LOG).map { it + "NULL" }.sortedBy { it.toString() }, after.getValue(OPEN_LOG))
        val receipts = before.getValue(OPERATIONS).map { row ->
            val requestId = row[REQUEST_ID].takeUnless { it == "NULL" } ?: "legacy:${row[0]}"
            row.take(REQUEST_ID) + requestId + row.drop(REQUEST_ID + 1) + List(RECEIPT_COLUMNS) { "NULL" }
        }
        assertEquals(receipts.sortedBy { it.toString() }, after.getValue(OPERATIONS))
    }

    @Test
    fun `every stored value is read by UUID`() = runTest {
        val pendingAt = instants("SELECT prize_id, created_at FROM pending_prizes")
        val openedAt = instants("SELECT prize_id, opened_at FROM open_log")
        fun pending(crateId: String, prizeId: String) = PendingPrize(crateId, prizeId, pendingAt.getValue(prizeId))
        fun opened(crateId: String, prizeId: String, prizeName: String, keyType: KeyType) =
            OpenHistoryEntry(crateId, prizeId, prizeName, keyType, openedAt.getValue(prizeId))
        val createdAt = instants("SELECT operation_id, created_at FROM open_operations")
        val updatedAt = instants("SELECT operation_id, updated_at FROM open_operations")
        val alexOperation = OpenOperation(
            operationId = "op-alex-1",
            requestId = "req-alex-1",
            uuid = ALEX,
            crateId = "legendary",
            keyType = KeyType.Virtual,
            state = OpenOperationState.DELIVERED,
            prizeId = "diamond_pack",
            errorMessage = null,
            createdAt = createdAt.getValue("op-alex-1"),
            updatedAt = updatedAt.getValue("op-alex-1"),
        )
        val blakeOperation = OpenOperation(
            operationId = "op-blake-1",
            requestId = "legacy:op-blake-1",
            uuid = BLAKE,
            crateId = "common",
            keyType = KeyType.Physical,
            state = OpenOperationState.FAILED,
            prizeId = null,
            errorMessage = "inventory full",
            createdAt = createdAt.getValue("op-blake-1"),
            updatedAt = updatedAt.getValue("op-blake-1"),
        )
        val caseyOperation = OpenOperation(
            operationId = "op-casey-1",
            requestId = "req-casey-1",
            uuid = CASEY,
            crateId = "legendary",
            keyType = KeyType.Virtual,
            state = OpenOperationState.RECOVERABLE,
            prizeId = "emerald_pack",
            errorMessage = "server stopped",
            createdAt = createdAt.getValue("op-casey-1"),
            updatedAt = updatedAt.getValue("op-casey-1"),
        )

        withStorage { storage ->
            VIRTUAL_KEYS.forEach { (key, amount) -> assertEquals(amount, storage.getVirtualKeys(key.first, key.second)) }
            PITY.forEach { (key, count) -> assertEquals(count, storage.getPityCount(key.first, key.second)) }
            COOLDOWNS.forEach { (key, at) -> assertEquals(at, storage.getCooldown(key.first, key.second)) }

            assertEquals(
                listOf(pending("legendary", "diamond_pack"), pending("common", "iron_pack")),
                storage.getPendingPrizes(ALEX).map { it.copy(id = 0) },
            )
            assertEquals(emptyList<PendingPrize>(), storage.getPendingPrizes(BLAKE))
            assertEquals(listOf(pending("legendary", "emerald_pack")), storage.getPendingPrizes(CASEY).map { it.copy(id = 0) })

            assertEquals(
                listOf(
                    opened("legendary", "gold_pack", "Gold Pack", KeyType.Physical),
                    opened("legendary", "diamond_pack", "<aqua>Diamond Pack", KeyType.Virtual),
                ),
                storage.listOpenHistory(ALEX, 200),
            )
            assertEquals(
                listOf(opened("common", "iron_pack", "Iron Pack", KeyType.Virtual)),
                storage.listOpenHistory(BLAKE, 200),
            )
            assertEquals(emptyList<OpenHistoryEntry>(), storage.listOpenHistory(CASEY, 200))
            assertEquals(2, storage.countOpens(ALEX, "legendary"))
            assertEquals(1, storage.countTotalOpens(BLAKE))
            assertEquals(listOf(ALEX, ALEX), storage.listRecentWinners("legendary", 10).map { it.uuid })
            assertEquals(BLAKE, storage.getLatestOpen("common")?.uuid)

            assertEquals(listOf(caseyOperation, blakeOperation, alexOperation), storage.listRecentOpenOperations(500))
            assertEquals(alexOperation, storage.findOpenOperationByRequest("req-alex-1", ALEX, "legendary"))
            assertEquals(caseyOperation, storage.findOpenOperationByRequest("req-casey-1", CASEY, "legendary"))
            assertEquals(blakeOperation, storage.findOpenOperationByRequest("legacy:op-blake-1", BLAKE, "common"))

            assertEquals(ANCHORS, storage.listCrateAnchors())
            ANCHORS.forEach { assertEquals(it, storage.getCrateAnchor(it.worldKey, it.x, it.y, it.z)) }
        }
    }

    @Test
    fun `a write after the start changes the stored row`() = runTest {
        val legendary = ANCHORS.first()

        withStorage { storage ->
            assertTrue(storage.tryConsumeVirtualKeys(ALEX, "legendary", 2))
            storage.setPityCount(BLAKE, "common", 0)
            storage.setCooldown(ALEX, "legendary", Instant.parse("2026-12-01T00:00:00Z"))
            storage.upsertCrateAnchor("mythic", legendary.worldKey, legendary.x, legendary.y, legendary.z)
        }

        withStorage { storage ->
            assertEquals(5, storage.getVirtualKeys(ALEX, "legendary"))
            assertEquals(0, storage.getPityCount(BLAKE, "common"))
            assertEquals(Instant.parse("2026-12-01T00:00:00Z"), storage.getCooldown(ALEX, "legendary"))
            assertEquals(
                legendary.copy(crateId = "mythic"),
                storage.getCrateAnchor(legendary.worldKey, legendary.x, legendary.y, legendary.z),
            )
        }
        val rows = database.rows()
        assertEquals(3, rows.getValue("virtual_keys").size)
        assertEquals(2, rows.getValue("pity").size)
        assertEquals(2, rows.getValue("cooldowns").size)
        assertEquals(2, rows.getValue("crate_anchors").size)
    }

    @Test
    fun `a second start changes nothing`() = runTest {
        withStorage { }
        val first = database.rows()

        withStorage { }

        assertEquals(first, database.rows())
    }

    private companion object {
        const val OPERATIONS = "open_operations"

        /** The column of the request id in the rows of [OPERATIONS]. */
        const val REQUEST_ID = 1

        /** The number of columns migrations 8 and 12 add to [OPERATIONS]. */
        const val RECEIPT_COLUMNS = 14

        /** The columns migrations 9 to 12 add to `pending_prizes`, NULL on a row of Slate 0.6.0. */
        const val PENDING_COLUMNS = 8

        /** The open history, to which migration 12 adds the column `operation_id`, NULL on every row it finds. */
        const val OPEN_LOG = "open_log"

        /** The table of store key deliveries, which migration 13 creates empty. */
        const val KEY_DELIVERIES = "key_deliveries"

        /** The table of queued physical key gives, which migration 14 creates empty. */
        const val QUEUED_KEY_GIVES = "queued_key_gives"

        /** The table of key gives `/slate audit` lists, which migration 16 creates empty. */
        const val KEY_GIVES = "key_gives"

        /**
         * The pending prizes, to which migration 9 adds the column `remaining` and migration 10 the column `snapshot`,
         * each NULL on every row it finds.
         */
        const val PENDING = "pending_prizes"
    }

    /** Starts storage on the database, runs [block] and closes the storage. */
    protected suspend fun withStorage(block: suspend (TaffyStorage) -> Unit) {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), database.settings)
        storage.initialize()
        try {
            block(storage)
        } finally {
            storage.shutdown()
        }
    }

    private fun appliedMigrations(): List<Pair<Int, String>> = database.connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version, name FROM $versionTable ORDER BY version").use { result ->
                buildList {
                    while (result.next()) add(result.getInt(1) to result.getString(2))
                }
            }
        }
    }

    // The time in milliseconds since the epoch in the second column, by the text of the first.
    private fun instants(sql: String): Map<String, Instant> = database.connect().use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { result ->
                buildMap {
                    while (result.next()) put(result.getString(1), Instant.ofEpochMilli(result.getLong(2)))
                }
            }
        }
    }
}
