package so.alaz.slate.storage

import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import org.bukkit.plugin.Plugin
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.key.KeyType
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Redaction
import so.alaz.taffy.storage.Baseline
import so.alaz.taffy.storage.Migration
import so.alaz.taffy.storage.Row
import so.alaz.taffy.storage.Storage
import so.alaz.taffy.storage.StorageException
import so.alaz.taffy.storage.StorageSettings
import so.alaz.taffy.storage.Tx
import so.alaz.taffy.storage.TxWork

/**
 * [StorageService] over Taffy's [Storage], on SQLite, MySQL, MariaDB or PostgreSQL.
 *
 * [initialize] starts storage for [plugin] with [settings] and brings the schema up to date from the scripts
 * `db/migration/<dialect>/V<n>__<name>.sql` of [MIGRATIONS], first taking over a database that Slate 0.6.0 or earlier
 * set up, as [BASELINE] describes. It fails with what the future of [Storage.start] fails with, and a coroutine
 * cancelled while it waits cancels that future, so the storage the start builds closes itself.
 * [shutdown] cancels a start still running and closes the storage a start built, on the calling thread, waiting up to
 * [CLOSE_DRAIN] for the work already queued. It does nothing when [initialize] was never called.
 * [diagnostics] gives the state of storage for the server owner.
 *
 * Every other method runs one transaction: a read through [Storage.read] and a write through [Storage.async]. The
 * calling coroutine resumes on its own dispatcher once the transaction has ended. A write runs and is awaited even
 * when the calling coroutine is cancelled, so the caller gets the result of every write it submits.
 *
 * On MySQL, MariaDB and PostgreSQL writes run at the same time, so a write that depends on a stored value changes it
 * with one conditional or relative statement or an upsert, and no row count is read where MySQL and MariaDB count 0
 * for a row written with the values it already has.
 *
 * Thread-safe. [shutdown] must not be called on a database thread of [Storage].
 */
class TaffyStorage(
    private val plugin: Plugin,
    private val errors: ErrorReports,
    private val settings: StorageSettings,
    private val clock: Clock = Clock.systemUTC(),
) : StorageService {
    @Volatile
    private var starting: CompletableFuture<Storage>? = null

    @Volatile
    private var storage: Storage? = null

    @Volatile
    private var driverRead: CompletableFuture<String>? = null

    override suspend fun initialize() {
        val start = Storage.start(plugin, errors, settings, MIGRATIONS, BASELINE, clock)
        starting = start
        val started = start.await()
        storage = started
        driverRead = started.read(TxWork { it.driverNameAndVersion() })
    }

    /**
     * The state of storage, as the lines of a [DiagnosticReport] section. It never waits and never throws, so it is
     * safe on any thread.
     *
     * Before [initialize] it is the one line `State: not started`. After it, it is the lines [Storage.diagnostics]
     * gives for the start of [initialize]: the database, `State` with `open` or `closed` and the connections of each
     * pool, or the one `State` line of a start that is running, was cancelled or failed. Storage that started adds the
     * line `Driver` with the name and version of the JDBC driver of its connections, as [DatabaseMetaData] gives them,
     * read in a [Storage.read] when the start completed, or with `being read` or `could not be read` and the reason.
     *
     * The lines hold no host, user, password, connection URL or file path. The message of a failed start and of a
     * failed driver read pass through [Redaction.hide], and in them each occurrence of the configured server host, in
     * any letter case, and of the configured user and password, between characters that are not letters, digits or
     * underscores, is hidden.
     */
    fun diagnostics(): List<DiagnosticReport.Line> {
        val start = starting ?: return listOf(DiagnosticReport.Line(STATE, "not started"))
        val lines = Storage.diagnostics(start)
        if (start.isCompletedExceptionally && !start.isCancelled) return lines.map(::hideServerValues)
        val read = driverRead ?: return lines
        return lines + driverLine(read)
    }

    override suspend fun shutdown() {
        val start = starting ?: return
        start.cancel(false)
        // A start that completed after the coroutine of initialize was cancelled left its storage unassigned.
        if (start.isDone && !start.isCompletedExceptionally) start.join().close(CLOSE_DRAIN)
    }

    override suspend fun getVirtualKeys(uuid: UUID, crateId: String): Int = read { tx ->
        tx.queryOne(
            "SELECT amount FROM virtual_keys WHERE uuid = ? AND crate_id = ?",
            { it.uuid(uuid).text(crateId) },
            { it.int("amount") },
        ).orElse(0)
    }

    override suspend fun setVirtualKeys(uuid: UUID, crateId: String, amount: Int) {
        write { tx ->
            tx.update(tx.dialect().upsert("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE, listOf("amount"))) {
                it.uuid(uuid).text(crateId).intValue(amount.coerceAtLeast(0))
            }
        }
    }

    override suspend fun addVirtualKeys(uuid: UUID, crateId: String, amount: Int) {
        write { tx ->
            tx.update(tx.dialect().insertOrIgnore("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE)) {
                it.uuid(uuid).text(crateId).intValue(0)
            }
            tx.update(ADD_VIRTUAL_KEYS) {
                val delta = amount.toLong()
                it.integer(delta).integer(delta).integer(delta).uuid(uuid).text(crateId)
            }
        }
    }

    override suspend fun tryConsumeVirtualKeys(uuid: UUID, crateId: String, amount: Int): Boolean {
        if (amount <= 0) return true
        return write { tx ->
            tx.update("UPDATE virtual_keys SET amount = amount - ? WHERE uuid = ? AND crate_id = ? AND amount >= ?") {
                it.intValue(amount).uuid(uuid).text(crateId).intValue(amount)
            } > 0
        }
    }

    override suspend fun getPityCount(uuid: UUID, crateId: String): Int = read { tx ->
        tx.queryOne(
            "SELECT count FROM pity WHERE uuid = ? AND crate_id = ?",
            { it.uuid(uuid).text(crateId) },
            { it.int("count") },
        ).orElse(0)
    }

    override suspend fun setPityCount(uuid: UUID, crateId: String, count: Int) {
        write { tx ->
            tx.update(tx.dialect().upsert("pity", listOf("uuid", "crate_id", "count"), PLAYER_CRATE, listOf("count"))) {
                it.uuid(uuid).text(crateId).intValue(count.coerceAtLeast(0))
            }
        }
    }

    override suspend fun logOpen(uuid: UUID, crateId: String, prizeId: String, prizeName: String, keyType: KeyType) {
        write { tx ->
            tx.update(
                "INSERT INTO open_log (uuid, crate_id, prize_id, prize_name, key_type, opened_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?)",
            ) {
                it.uuid(uuid).text(crateId).text(prizeId).text(prizeName).text(keyType.serialized).time(tx.now())
            }
        }
    }

    override suspend fun addPendingPrize(uuid: UUID, crateId: String, prizeId: String) {
        write { tx ->
            tx.update("INSERT INTO pending_prizes (uuid, crate_id, prize_id, created_at) VALUES (?, ?, ?, ?)") {
                it.uuid(uuid).text(crateId).text(prizeId).time(tx.now())
            }
        }
    }

    override suspend fun getPendingPrizes(uuid: UUID): List<PendingPrize> = read { tx ->
        tx.query(
            "SELECT crate_id, prize_id, created_at FROM pending_prizes WHERE uuid = ? ORDER BY created_at, id",
            { it.uuid(uuid) },
            { PendingPrize(crateId = it.string("crate_id"), prizeId = it.string("prize_id"), createdAt = it.instant("created_at")) },
        )
    }

    override suspend fun clearPendingPrizes(uuid: UUID) {
        write { tx -> tx.update("DELETE FROM pending_prizes WHERE uuid = ?") { it.uuid(uuid) } }
    }

    override suspend fun getCooldown(uuid: UUID, crateId: String): Instant? = read { tx ->
        tx.queryOne(
            "SELECT last_open_at FROM cooldowns WHERE uuid = ? AND crate_id = ?",
            { it.uuid(uuid).text(crateId) },
            { it.time("last_open_at") },
        ).orElse(null)
    }

    override suspend fun setCooldown(uuid: UUID, crateId: String, at: Instant) {
        write { tx ->
            tx.update(
                tx.dialect().upsert(
                    "cooldowns",
                    listOf("uuid", "crate_id", "last_open_at"),
                    PLAYER_CRATE,
                    listOf("last_open_at"),
                ),
            ) { it.uuid(uuid).text(crateId).time(at) }
        }
    }

    override suspend fun countOpens(uuid: UUID, crateId: String): Int = read { tx ->
        tx.count("SELECT COUNT(*) AS opens FROM open_log WHERE uuid = ? AND crate_id = ?") {
            it.uuid(uuid).text(crateId)
        }
    }

    /**
     * Returns the most recently updated operation with the same request id, player and crate when
     * [OpenOperationCreate.requestId] is set and such an operation exists. Otherwise inserts the operation in state
     * [OpenOperationState.CREATED] with its `operation created` step, or, when an operation with the same
     * [OpenOperationCreate.operationId] already exists, returns that operation and writes nothing.
     */
    override suspend fun createOrGetOpenOperation(request: OpenOperationCreate): OpenOperation = write { tx ->
        val existing = request.requestId?.let { requestId ->
            tx.queryOne(
                "SELECT $OPERATION_COLUMNS FROM open_operations WHERE request_id = ? AND uuid = ? AND crate_id = ? " +
                    "ORDER BY updated_at DESC LIMIT 1",
                { it.text(requestId).uuid(request.uuid).text(request.crateId) },
                { it.toOpenOperation() },
            ).orElse(null)
        }
        if (existing != null) return@write existing
        val now = Instant.ofEpochMilli(tx.now().toEpochMilli())
        val inserted = tx.update(
            tx.dialect().insertOrIgnore(
                "open_operations",
                listOf(
                    "operation_id", "request_id", "uuid", "crate_id", "key_type", "state",
                    "prize_id", "error_message", "created_at", "updated_at",
                ),
                listOf("operation_id"),
            ),
        ) {
            it.text(request.operationId).text(request.requestId).uuid(request.uuid).text(request.crateId)
                .text(request.keyType.serialized).text(OpenOperationState.CREATED.name).text(null).text(null)
                .time(now).time(now)
        }
        if (inserted == 0) {
            return@write tx.queryOne(
                "SELECT $OPERATION_COLUMNS FROM open_operations WHERE operation_id = ?" + tx.dialect().forUpdate(),
                { it.text(request.operationId) },
                { it.toOpenOperation() },
            ).orElseThrow()
        }
        tx.update(INSERT_STEP) {
            it.text(request.operationId).text(OpenOperationState.CREATED.name).text("operation created").time(now)
        }
        OpenOperation(
            operationId = request.operationId,
            requestId = request.requestId,
            uuid = request.uuid,
            crateId = request.crateId,
            keyType = request.keyType,
            state = OpenOperationState.CREATED,
            prizeId = null,
            errorMessage = null,
            createdAt = now,
            updatedAt = now,
        )
    }

    override suspend fun findOpenOperationByRequest(requestId: String, uuid: UUID, crateId: String): OpenOperation? =
        read { tx ->
            tx.queryOne(
                "SELECT $OPERATION_COLUMNS FROM open_operations WHERE request_id = ? AND uuid = ? AND crate_id = ? " +
                    "ORDER BY updated_at DESC LIMIT 1",
                { it.text(requestId).uuid(uuid).text(crateId) },
                { it.toOpenOperation() },
            ).orElse(null)
        }

    /** @throws NoSuchElementException if no operation has [operationId] */
    override suspend fun updateOpenOperation(
        operationId: String,
        state: OpenOperationState,
        prizeId: String?,
        errorMessage: String?,
    ): OpenOperation = write { tx ->
        tx.update(
            "UPDATE open_operations SET state = ?, prize_id = ?, error_message = ?, updated_at = ? WHERE operation_id = ?",
        ) { it.text(state.name).text(prizeId).text(errorMessage).time(tx.now()).text(operationId) }
        tx.queryOne(
            "SELECT $OPERATION_COLUMNS FROM open_operations WHERE operation_id = ?",
            { it.text(operationId) },
            { it.toOpenOperation() },
        ).orElseThrow { NoSuchElementException("no open operation $operationId") }
    }

    override suspend fun appendOpenOperationStep(operationId: String, state: OpenOperationState, message: String?) {
        write { tx ->
            tx.update(INSERT_STEP) { it.text(operationId).text(state.name).text(message).time(tx.now()) }
        }
    }

    override suspend fun listRecentOpenOperations(limit: Int): List<OpenOperation> = read { tx ->
        tx.query(
            "SELECT $OPERATION_COLUMNS FROM open_operations ORDER BY updated_at DESC LIMIT ?",
            { it.intValue(limit.coerceIn(1, 500)) },
            { it.toOpenOperation() },
        )
    }

    override suspend fun listOpenHistory(uuid: UUID, limit: Int): List<OpenHistoryEntry> = read { tx ->
        tx.query(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE uuid = ? ORDER BY opened_at DESC, id DESC LIMIT ?",
            { it.uuid(uuid).intValue(limit.coerceIn(1, 200)) },
            { it.toOpenHistoryEntry() },
        )
    }

    override suspend fun getLatestOpen(crateId: String): GlobalOpenHistoryEntry? = read { tx ->
        tx.queryOne(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE crate_id = ? ORDER BY opened_at DESC, id DESC LIMIT 1",
            { it.text(crateId) },
            { it.toGlobalOpenHistoryEntry() },
        ).orElse(null)
    }

    override suspend fun getLatestOpen(uuid: UUID, crateId: String): OpenHistoryEntry? = read { tx ->
        tx.queryOne(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE uuid = ? AND crate_id = ? " +
                "ORDER BY opened_at DESC, id DESC LIMIT 1",
            { it.uuid(uuid).text(crateId) },
            { it.toOpenHistoryEntry() },
        ).orElse(null)
    }

    override suspend fun countTotalOpens(uuid: UUID): Int = read { tx ->
        tx.count("SELECT COUNT(*) AS opens FROM open_log WHERE uuid = ?") { it.uuid(uuid) }
    }

    override suspend fun countTotalOpens(crateId: String): Int = read { tx ->
        tx.count("SELECT COUNT(*) AS opens FROM open_log WHERE crate_id = ?") { it.text(crateId) }
    }

    override suspend fun listRecentWinners(crateId: String, limit: Int): List<GlobalOpenHistoryEntry> = read { tx ->
        tx.query(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE crate_id = ? ORDER BY opened_at DESC, id DESC LIMIT ?",
            { it.text(crateId).intValue(limit.coerceIn(1, 100)) },
            { it.toGlobalOpenHistoryEntry() },
        )
    }

    override suspend fun upsertCrateAnchor(crateId: String, worldKey: String, x: Int, y: Int, z: Int) {
        write { tx ->
            tx.update(
                tx.dialect().upsert(
                    "crate_anchors",
                    listOf("crate_id", "world_key", "x", "y", "z", "created_at"),
                    listOf("world_key", "x", "y", "z"),
                    listOf("crate_id"),
                ),
            ) { it.text(crateId).text(worldKey).intValue(x).intValue(y).intValue(z).time(tx.now()) }
        }
    }

    override suspend fun getCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): CrateAnchor? = read { tx ->
        tx.queryOne(
            "SELECT $ANCHOR_COLUMNS FROM crate_anchors WHERE world_key = ? AND x = ? AND y = ? AND z = ?",
            { it.text(worldKey).intValue(x).intValue(y).intValue(z) },
            { it.toCrateAnchor() },
        ).orElse(null)
    }

    override suspend fun removeCrateAnchor(worldKey: String, x: Int, y: Int, z: Int): Boolean = write { tx ->
        tx.update("DELETE FROM crate_anchors WHERE world_key = ? AND x = ? AND y = ? AND z = ?") {
            it.text(worldKey).intValue(x).intValue(y).intValue(z)
        } > 0
    }

    override suspend fun listCrateAnchors(): List<CrateAnchor> = read { tx ->
        tx.query("SELECT $ANCHOR_COLUMNS FROM crate_anchors ORDER BY created_at, id", Tx.Binder.NONE) {
            it.toCrateAnchor()
        }
    }

    private suspend fun <T> read(work: (Tx) -> T): T = started().read(TxWork { work(it) }).await()

    private suspend fun <T> write(work: (Tx) -> T): T =
        withContext(NonCancellable) { started().async(TxWork { work(it) }).await() }

    private fun started(): Storage = checkNotNull(storage) { "Slate's storage has not started" }

    private fun driverLine(read: CompletableFuture<String>): DiagnosticReport.Line = when (read.state()) {
        Future.State.RUNNING -> DiagnosticReport.Line(DRIVER, "being read")
        Future.State.SUCCESS -> DiagnosticReport.Line(DRIVER, read.resultNow())
        Future.State.CANCELLED -> DiagnosticReport.Line(DRIVER, "could not be read")
        Future.State.FAILED -> {
            val failure = read.exceptionNow()
            val reason = failure.message?.takeIf { it.isNotBlank() } ?: failure.javaClass.name
            hideServerValues(DiagnosticReport.Line.redacted(DRIVER, "could not be read: $reason"))
        }
    }

    private fun hideServerValues(line: DiagnosticReport.Line): DiagnosticReport.Line {
        val server = settings.server() ?: return line
        val value = line.value()
            .hideWord(server.host(), HOST_HIDDEN, ignoreCase = true)
            .hideWord(server.user(), USER_HIDDEN, ignoreCase = false)
            .hideWord(server.password(), PASSWORD_HIDDEN, ignoreCase = false)
        return DiagnosticReport.Line(line.label(), value)
    }

    private fun String.hideWord(word: String, hidden: String, ignoreCase: Boolean): String {
        if (word.isBlank()) return this
        val options = if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        return Regex(NOT_WORD_BEFORE + Regex.escape(word) + NOT_WORD_AFTER, options)
            .replace(this, Regex.escapeReplacement(hidden))
    }

    /** The name and version of the JDBC driver of this transaction's connection. */
    private fun Tx.driverNameAndVersion(): String {
        val metaData = connection().metaData
        return "${metaData.driverName} ${metaData.driverVersion}"
    }

    /** The connection of this transaction, held in the one [Connection] field of [Tx], which has no accessor. */
    private fun Tx.connection(): Connection {
        val field = Tx::class.java.declaredFields.single { it.type == Connection::class.java }
        field.isAccessible = true
        return field.get(this) as Connection
    }

    private fun Tx.count(sql: String, binder: Tx.Binder): Int =
        queryOne(sql, binder) { it.long("opens") }.orElse(0L).toInt()

    private fun Row.string(column: String): String = checkNotNull(text(column)) { "$column is NULL" }

    private fun Row.int(column: String): Int = checkNotNull(intValue(column)) { "$column is NULL" }

    private fun Row.long(column: String): Long = checkNotNull(integer(column)) { "$column is NULL" }

    private fun Row.instant(column: String): Instant = checkNotNull(time(column)) { "$column is NULL" }

    private fun Row.playerId(column: String): UUID = checkNotNull(uuid(column)) { "$column is NULL" }

    private fun Row.toOpenOperation() = OpenOperation(
        operationId = string("operation_id"),
        requestId = text("request_id"),
        uuid = playerId("uuid"),
        crateId = string("crate_id"),
        keyType = string("key_type").toKeyType(),
        state = OpenOperationState.valueOf(string("state")),
        prizeId = text("prize_id"),
        errorMessage = text("error_message"),
        createdAt = instant("created_at"),
        updatedAt = instant("updated_at"),
    )

    private fun Row.toOpenHistoryEntry() = OpenHistoryEntry(
        crateId = string("crate_id"),
        prizeId = string("prize_id"),
        prizeName = string("prize_name"),
        keyType = string("key_type").toKeyType(),
        openedAt = instant("opened_at"),
    )

    private fun Row.toGlobalOpenHistoryEntry() = GlobalOpenHistoryEntry(
        uuid = playerId("uuid"),
        crateId = string("crate_id"),
        prizeId = string("prize_id"),
        prizeName = string("prize_name"),
        keyType = string("key_type").toKeyType(),
        openedAt = instant("opened_at"),
    )

    private fun Row.toCrateAnchor() = CrateAnchor(
        crateId = string("crate_id"),
        worldKey = string("world_key"),
        x = int("x"),
        y = int("y"),
        z = int("z"),
    )

    private val KeyType.serialized: String
        get() = when (this) {
            KeyType.Physical -> "PHYSICAL"
            KeyType.Virtual -> "VIRTUAL"
        }

    private fun String.toKeyType(): KeyType = when (uppercase()) {
        "PHYSICAL" -> KeyType.Physical
        else -> KeyType.Virtual
    }

    companion object {
        /** Slate's schema steps. Each has a script under `db/migration/<dialect>/` for SQLite, MySQL, MariaDB and PostgreSQL. */
        val MIGRATIONS: List<Migration> = listOf(
            Migration(1, "init"),
            Migration(2, "anchors"),
            Migration(3, "missing_core_tables"),
            Migration(4, "open_operations"),
            Migration(5, "open_operation_id_lengths"),
            Migration(6, "open_log_indexes"),
            Migration(7, "currency"),
        )

        /**
         * The version table of Slate 0.6.0 and earlier, `slate_schema_version`, with one row per applied migration.
         *
         * On a database that has no version table of Taffy's yet, a start records the migrations up to the highest
         * version in it as applied without running them, renames it to `slate_schema_version_baseline` and runs the
         * migrations above that version. On SQLite it first copies the database file into `backups/`. When the
         * database lacks a table or a column that the scripts of those migrations create, the start stops before it
         * changes anything.
         *
         * Taffy's version table on MySQL, MariaDB and PostgreSQL has the same name, so a table of that name in another
         * layout is taken over, and one in Taffy's layout is Taffy's own and the baseline is ignored. On SQLite Taffy's
         * version table is `schema_version`.
         *
         * The rows are read as stored: Slate 0.6.0 wrote UUIDs on SQLite as 16-byte blobs and on PostgreSQL as `uuid`,
         * the shapes [so.alaz.taffy.storage.Params.uuid] binds.
         */
        val BASELINE: Baseline = Baseline.versionTable("slate_schema_version").takeOverSameName().checkSchema()

        /** How long [shutdown] waits for the database work already queued. */
        val CLOSE_DRAIN: Duration = Duration.ofSeconds(10)

        /**
         * Whether [failure], a failure of [initialize], is a failure of the database or its settings: a
         * [StorageException], or a failure that is, or is caused by, an [SQLException], such as a statement the
         * database refuses or a connection pool that cannot connect.
         */
        fun isDatabaseFailure(failure: Throwable): Boolean =
            failure is StorageException ||
                generateSequence(failure) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is SQLException }

        private const val MAX_CAUSE_DEPTH = 16

        private const val STATE = "State"
        private const val DRIVER = "Driver"
        private const val HOST_HIDDEN = "[host hidden]"
        private const val USER_HIDDEN = "[user hidden]"
        private const val PASSWORD_HIDDEN = "[redacted]"
        private const val NOT_WORD_BEFORE = "(?<![\\p{L}\\p{N}_])"
        private const val NOT_WORD_AFTER = "(?![\\p{L}\\p{N}_])"

        private val PLAYER_CRATE = listOf("uuid", "crate_id")
        private val VIRTUAL_KEY_COLUMNS = listOf("uuid", "crate_id", "amount")

        /** Adds a whole number to a stored key balance, held between 0 and [Int.MAX_VALUE]. */
        private const val ADD_VIRTUAL_KEYS =
            "UPDATE virtual_keys SET amount = CASE WHEN amount + ? < 0 THEN 0 " +
                "WHEN amount + ? > ${Int.MAX_VALUE} THEN ${Int.MAX_VALUE} ELSE amount + ? END " +
                "WHERE uuid = ? AND crate_id = ?"

        private const val INSERT_STEP =
            "INSERT INTO open_operation_steps (operation_id, state, message, created_at) VALUES (?, ?, ?, ?)"

        private const val OPERATION_COLUMNS =
            "operation_id, request_id, uuid, crate_id, key_type, state, prize_id, error_message, created_at, updated_at"

        private const val OPEN_LOG_COLUMNS = "uuid, crate_id, prize_id, prize_name, key_type, opened_at"

        private const val ANCHOR_COLUMNS = "crate_id, world_key, x, y, z"
    }
}
