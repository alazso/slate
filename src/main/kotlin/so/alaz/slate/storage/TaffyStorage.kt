package so.alaz.slate.storage

import java.io.IOException
import java.math.BigDecimal
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bukkit.plugin.Plugin
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.crate.anchor.CrateAnchorRemoval
import so.alaz.slate.key.KeyDropLocation
import so.alaz.slate.key.KeyType
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Redaction
import so.alaz.taffy.storage.Baseline
import so.alaz.taffy.storage.CommitUnknownException
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.Migration
import so.alaz.taffy.storage.MoneyColumn
import so.alaz.taffy.storage.Params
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
 * [shutdown] cancels a start still running, waits for a [restore] that is running to end and closes the storage the
 * latest start built, on the calling thread, waiting up to [CLOSE_DRAIN] for the work already queued. It does nothing
 * when [initialize] was never called. [diagnostics] gives the state of storage for the server owner.
 *
 * On SQLite, [backup] copies the running database into [backupFolder], and [restore] replaces the database with a
 * copy and starts storage on it again. The same [TaffyStorage] serves every caller before and after a restore.
 *
 * Every other method runs one transaction: a read through [Storage.read] and a write through [Storage.async]. The
 * calling coroutine resumes on its own dispatcher once the transaction has ended. A write runs and is awaited even
 * when the calling coroutine is cancelled, so the caller gets the result of every write it submits. A write or a
 * [backup] called from the moment a [restore] begins to copy the database waits until the restore has ended and then
 * runs on the storage it left running. A read waits the same way only from the moment the restore begins to close
 * storage, and before that runs on the storage being copied. Work that the restore's close refused before it ran is
 * submitted again once the restore has ended.
 *
 * On MySQL, MariaDB and PostgreSQL writes run at the same time, so a write that depends on a stored value changes it
 * with one conditional or relative statement or an upsert, and no row count is read where MySQL and MariaDB count 0
 * for a row written with the values it already has.
 *
 * [open] starts the storage of [initialize] and of a [restore]; it is [Storage.start] with [MIGRATIONS] and [BASELINE]
 * unless a test passes another. When [readsBackUnknownCommits] is true, a receipt write whose commit fails with
 * [CommitUnknownException] is read back through [Storage.async], as [advanceOpenOperation] describes; it is true on
 * SQLite, where that read runs behind the write on the one writer connection, unless a test passes another value.
 *
 * Thread-safe. [shutdown] must not be called on a database thread of [Storage].
 */
class TaffyStorage(
    private val plugin: Plugin,
    private val errors: ErrorReports,
    private val settings: StorageSettings,
    private val clock: Clock = Clock.systemUTC(),
    private val readsBackUnknownCommits: Boolean = settings.dialect() == Dialect.SQLITE,
    private val open: (Plugin, ErrorReports, StorageSettings, Clock) -> CompletableFuture<Storage> = { owner, reports, start, time ->
        Storage.start(owner, reports, start, MIGRATIONS, BASELINE, time)
    },
) : StorageService {
    @Volatile
    private var starting: CompletableFuture<Storage>? = null

    @Volatile
    private var storage: Storage? = null

    @Volatile
    private var driverRead: CompletableFuture<String>? = null

    /**
     * Completes when the running [restore] ends. Set from the restore's copy of the database until it ends, and null
     * otherwise. Writes and backups wait for it.
     */
    @Volatile
    private var writesHeld: CompletableDeferred<Unit>? = null

    /** [writesHeld] from the restore's close of storage until the restore ends, and null otherwise. Reads wait for it. */
    @Volatile
    private var readsHeld: CompletableDeferred<Unit>? = null

    @Volatile
    private var closed = false

    /** Held by a [restore] while it runs and by [shutdown] while it closes storage. */
    private val lifecycle = Mutex()

    /** The database this storage runs on. */
    val dialect: Dialect
        get() = settings.dialect()

    /** The name of [dialect] for the server owner: `SQLite`, `MySQL`, `MariaDB` or `PostgreSQL`. */
    val databaseName: String
        get() = when (dialect) {
            Dialect.SQLITE -> "SQLite"
            Dialect.MYSQL -> "MySQL"
            Dialect.MARIADB -> "MariaDB"
            Dialect.POSTGRES -> "PostgreSQL"
        }

    /** The folder of the plugin's data path that [Storage] writes the copies of a SQLite database into. */
    val backupFolder: Path
        get() = plugin.dataPath.resolve(BACKUP_FOLDER)

    /** Whether a [restore] holds writes now, from its copy of the database until it ends. */
    internal val restoreHoldsWrites: Boolean
        get() = writesHeld != null

    override suspend fun initialize() {
        val start = open(plugin, errors, settings, clock)
        starting = start
        opened(start.await())
    }

    /**
     * Copies the SQLite database into [backupFolder] with [Storage.backup], as
     * `manual-<label>-<UTC yyyyMMdd-HHmmss>.db` with the time of the storage clock, and keeps the newest [keep] copies
     * under [label]. The copy is taken on the writer thread with `VACUUM INTO`, behind the writes submitted before it,
     * so it holds each of them and no part of a later one. Reads keep running while it is taken.
     *
     * @param label 1 to 64 ASCII letters, digits, dots, underscores and hyphens
     * @param keep how many copies under [label] to keep, 1 or more
     * @return the file of the copy
     * @throws IllegalStateException if storage runs on MySQL, MariaDB or PostgreSQL, or is not running
     * @throws IllegalArgumentException if the label is out of its range or [keep] is below 1
     */
    suspend fun backup(label: String, keep: Int = MANUAL_BACKUP_KEEP): Path {
        check(dialect == Dialect.SQLITE) {
            "a backup copies a SQLite database file, and this storage runs on $databaseName"
        }
        return onStorage({ writesHeld }) { it.backup(label, keep) }
    }

    /**
     * Replaces the SQLite database with [backup], a SQLite database file, and starts storage on it again, as the
     * taffy-storage package documentation describes a restore. It runs on a thread of [Dispatchers.IO], and once
     * begun it runs to its end even when the calling coroutine is cancelled. In order, it:
     *
     * 1. copies [backup] beside the database file, under the file's name followed by `.restoring`;
     * 2. copies the running database with [Storage.backup] under the label [PRE_RESTORE_LABEL], keeping the newest
     *    [MANUAL_BACKUP_KEEP] of those copies;
     * 3. closes storage with [Storage.close], waiting up to [CLOSE_DRAIN] for the work already queued;
     * 4. deletes the `-wal` and `-shm` files of the database and moves the file of step 1 over the database file;
     * 5. starts storage again, which brings the schema up to date and takes over a database of Slate 0.6.0 or earlier.
     *
     * When step 1 or 2 fails, or work is still running once the drain of step 3 has run out, the database is left as it
     * is and storage runs on it, started again after step 3. When step 4 fails the database file is left as it is,
     * and when step 5 fails the copy of step 2 is put in its place the same way, and storage starts again on it.
     * When Slate disables during the restore, the database file is left as it is, or the copy of step 2 is put in its
     * place once step 4 has run, and storage does not start again.
     *
     * @param started called in the calling coroutine once no other restore runs and storage runs, before step 1
     * @return [RestoreResult.Restored] with the copy of step 2, [RestoreResult.Busy] when another restore is running,
     *     [RestoreResult.NotRestored] when storage runs on the database as it was, and [RestoreResult.Stopped] when
     *     storage was not running, could not start again or Slate disabled during the restore
     * @throws IllegalStateException if storage runs on MySQL, MariaDB or PostgreSQL
     */
    suspend fun restore(backup: Path, started: () -> Unit = {}): RestoreResult {
        check(dialect == Dialect.SQLITE) {
            "a restore replaces a SQLite database file, and this storage runs on $databaseName"
        }
        if (!lifecycle.tryLock()) return RestoreResult.Busy
        try {
            if (closed || storage == null) return RestoreResult.Stopped(IllegalStateException(NOT_RUNNING))
            started()
            return withContext(Dispatchers.IO + NonCancellable) { replaceWith(backup) }
        } finally {
            lifecycle.unlock()
        }
    }

    /**
     * The state of storage, as the lines of a [DiagnosticReport] section. It never waits and never throws, so it is
     * safe on any thread.
     *
     * Before [initialize] it is the one line `State: not started`. After it, it is the lines [Storage.diagnostics]
     * gives for the latest start, of [initialize] or of a [restore]: the database, `State` with `open` or `closed` and
     * the connections of each pool, or the one `State` line of a start that is running, was cancelled or failed.
     * Storage that started adds the line `Driver` with the name and version of the JDBC driver of its connections, as
     * [DatabaseMetaData] gives them, read in a [Storage.read] when the start completed, or with `being read` or
     * `could not be read` and the reason.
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
        closed = true
        // Cancelling a start that a running restore waits for ends that restore without starting storage again.
        (starting ?: return).cancel(false)
        lifecycle.withLock {
            val start = starting ?: return@withLock
            start.cancel(false)
            // A start that completed after the coroutine of initialize was cancelled left its storage unassigned.
            if (start.isDone && !start.isCompletedExceptionally) start.join().close(CLOSE_DRAIN)
        }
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
            tx.update(CONSUME_VIRTUAL_KEYS) {
                it.intValue(amount).uuid(uuid).text(crateId).intValue(amount)
            } > 0
        }
    }

    override suspend fun takeVirtualKeys(uuid: UUID, crateId: String, amount: Int) {
        if (amount <= 0) return
        write { tx -> tx.update(TAKE_VIRTUAL_KEYS) { it.intValue(amount).intValue(amount).uuid(uuid).text(crateId) } }
    }

    /**
     * The insert of the record counts 1 when it wrote the row and 0 when the row exists, on every database: MySQL and
     * MariaDB connections count affected rows, and the conflict changes no value.
     */
    override suspend fun recordKeyDelivery(
        delivery: KeyDelivery,
        creditVirtualKeys: Boolean,
        give: KeyGiveRecord?,
    ): Boolean = write { tx ->
        val recorded = tx.update(tx.dialect().insertOrIgnore("key_deliveries", KEY_DELIVERY_COLUMNS, KEY_DELIVERY_KEY)) {
            it.text(delivery.transactionId).uuid(delivery.uuid).text(delivery.crateId).intValue(delivery.amount)
                .text(delivery.keyType.serialized).time(tx.now())
        } > 0
        if (recorded && give != null) insertKeyGives(tx, listOf(give))
        if (recorded && creditVirtualKeys && delivery.amount > 0) {
            tx.update(tx.dialect().insertOrIgnore("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE)) {
                it.uuid(delivery.uuid).text(delivery.crateId).intValue(0)
            }
            tx.update(ADD_VIRTUAL_KEYS) {
                val delta = delivery.amount.toLong()
                it.integer(delta).integer(delta).integer(delta).uuid(delivery.uuid).text(delivery.crateId)
            }
        }
        recorded
    }

    /**
     * The records are inserted in the order of their transaction id, player and crate, so concurrent calls over the
     * same deliveries take the row locks in one order.
     */
    override suspend fun recordKeyDeliveries(
        deliveries: List<KeyDelivery>,
        creditVirtualKeys: Boolean,
        gives: List<KeyGiveRecord>,
    ): List<KeyDelivery> {
        if (deliveries.isEmpty()) return emptyList()
        val ordered = deliveries.sortedWith(KEY_DELIVERY_ORDER)
        return write { tx ->
            val recorded = ordered.filter { delivery ->
                tx.update(tx.dialect().insertOrIgnore("key_deliveries", KEY_DELIVERY_COLUMNS, KEY_DELIVERY_KEY)) {
                    it.text(delivery.transactionId).uuid(delivery.uuid).text(delivery.crateId).intValue(delivery.amount)
                        .text(delivery.keyType.serialized).time(tx.now())
                } > 0
            }
            val recordedKeys = recorded.mapTo(HashSet()) { Triple(it.transactionId, it.uuid, it.crateId) }
            insertKeyGives(tx, gives.filter { Triple(it.transactionId, it.uuid, it.crateId) in recordedKeys })
            if (creditVirtualKeys) {
                creditVirtualKeys(tx, recorded.filter { it.amount > 0 }.map { VirtualCredit(it.uuid, it.crateId, it.amount) })
            }
            recorded
        }
    }

    override suspend fun addVirtualKeysToEach(uuids: Collection<UUID>, crateId: String, amount: Int, gives: List<KeyGiveRecord>) {
        if (uuids.isEmpty() || amount <= 0) return
        val credits = uuids.distinct().sortedBy(UUID::toString).map { VirtualCredit(it, crateId, amount) }
        write { tx ->
            creditVirtualKeys(tx, credits)
            insertKeyGives(tx, gives)
        }
    }

    override suspend fun recordKeyGive(give: KeyGiveRecord) {
        write { tx ->
            insertKeyGives(tx, listOf(give))
            if (give.virtual > 0) creditVirtualKeys(tx, listOf(VirtualCredit(give.uuid, give.crateId, give.virtual)))
        }
    }

    override suspend fun listKeyGives(filter: ReceiptFilter, offset: Int, limit: Int): KeyGivePage = read { tx ->
        val conditions = mutableListOf<String>()
        val binders = mutableListOf<(Params) -> Unit>()
        when {
            filter.uuid != null -> {
                conditions += "uuid = ?"
                binders += { it.uuid(filter.uuid) }
            }
            filter.playerName != null -> {
                conditions += "LOWER(player_name) = ?"
                binders += { it.text(filter.playerName.lowercase(Locale.ROOT)) }
            }
        }
        filter.crateId?.let { crateId ->
            conditions += "crate_id = ?"
            binders += { it.text(crateId) }
        }
        filter.createdFrom?.let { from ->
            conditions += "created_at >= ?"
            binders += { it.time(from) }
        }
        filter.createdBefore?.let { before ->
            conditions += "created_at < ?"
            binders += { it.time(before) }
        }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
        val filtered = Tx.Binder { params -> binders.forEach { it(params) } }
        val total = tx.queryOne("SELECT COUNT(*) AS gives FROM key_gives$where", filtered) { it.integer("gives") ?: 0L }
            .orElse(0L)
        val gives = tx.query(
            "SELECT $KEY_GIVE_COLUMNS FROM key_gives$where ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?",
            { params ->
                filtered.bind(params)
                params.intValue(limit.coerceIn(1, 500)).intValue(offset.coerceAtLeast(0))
            },
            { it.toKeyGiveRecord() },
        )
        KeyGivePage(gives, total.toInt())
    }

    /** Inserts each of [gives] into `key_gives`, with the time of [tx] as its creation time, through one batch. */
    private fun insertKeyGives(tx: Tx, gives: List<KeyGiveRecord>) {
        if (gives.isEmpty()) return
        val now = tx.now()
        tx.batch(
            INSERT_KEY_GIVE,
            gives.map { give ->
                Tx.Binder {
                    val drop = give.droppedAt
                    it.uuid(give.uuid).text(give.playerName?.take(KeyGiveRecord.MAX_PLAYER_NAME_LENGTH)).text(give.crateId)
                        .text(give.keyType.serialized).intValue(give.amount).text(give.sourceName)
                        .text(give.transactionId).intValue(give.placed).intValue(give.dropped)
                        .text(drop?.world?.take(KeyGiveRecord.MAX_WORLD_LENGTH)).intValue(drop?.x).intValue(drop?.y)
                        .intValue(drop?.z).intValue(give.virtual).intValue(give.queued).text(give.serverId).time(now)
                }
            },
        )
    }

    /** Adds the amount of each of [credits] to its player's virtual keys of its crate, through two batched statements. */
    private fun creditVirtualKeys(tx: Tx, credits: List<VirtualCredit>) {
        if (credits.isEmpty()) return
        tx.batch(
            tx.dialect().insertOrIgnore("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE),
            credits.map { credit -> Tx.Binder { it.uuid(credit.uuid).text(credit.crateId).intValue(0) } },
        )
        tx.batch(
            ADD_VIRTUAL_KEYS,
            credits.map { credit ->
                Tx.Binder {
                    val delta = credit.amount.toLong()
                    it.integer(delta).integer(delta).integer(delta).uuid(credit.uuid).text(credit.crateId)
                }
            },
        )
    }

    private data class VirtualCredit(val uuid: UUID, val crateId: String, val amount: Int)

    override suspend fun removeKeyDelivery(transactionId: String, uuid: UUID, crateId: String): Boolean = write { tx ->
        tx.update("DELETE FROM key_deliveries WHERE transaction_id = ? AND uuid = ? AND crate_id = ?") {
            it.text(transactionId).uuid(uuid).text(crateId)
        } > 0
    }

    override suspend fun queueKeyGive(give: QueuedKeyGive, delivery: KeyDelivery?, record: KeyGiveRecord?): Boolean = write { tx ->
        if (delivery != null) {
            val recorded = tx.update(tx.dialect().insertOrIgnore("key_deliveries", KEY_DELIVERY_COLUMNS, KEY_DELIVERY_KEY)) {
                it.text(delivery.transactionId).uuid(delivery.uuid).text(delivery.crateId).intValue(delivery.amount)
                    .text(delivery.keyType.serialized).time(tx.now())
            } > 0
            if (!recorded) return@write false
        }
        tx.update(INSERT_QUEUED_KEY_GIVE) {
            it.uuid(give.uuid).text(give.playerName.take(QueuedKeyGive.MAX_PLAYER_NAME_LENGTH)).text(give.crateId)
                .intValue(give.amount).bool(give.silent).text(give.transactionId).time(tx.now())
        }
        if (record != null) insertKeyGives(tx, listOf(record))
        true
    }

    /**
     * The records are inserted in the order of their transaction id, player and crate, so concurrent calls over the
     * same deliveries take the row locks in one order.
     */
    override suspend fun queueKeyDeliveries(queued: List<QueuedDelivery>, claimId: String, serverId: String): List<QueuedKeyGive> {
        if (queued.isEmpty()) return emptyList()
        val ordered = queued.sortedWith(compareBy(KEY_DELIVERY_ORDER) { it.delivery })
        return write { tx ->
            val now = Instant.ofEpochMilli(tx.now().toEpochMilli())
            val recorded = ordered.filter { entry ->
                val delivery = entry.delivery
                tx.update(tx.dialect().insertOrIgnore("key_deliveries", KEY_DELIVERY_COLUMNS, KEY_DELIVERY_KEY)) {
                    it.text(delivery.transactionId).uuid(delivery.uuid).text(delivery.crateId).intValue(delivery.amount)
                        .text(delivery.keyType.serialized).time(now)
                } > 0
            }
            val stored = recorded.map { entry ->
                val give = entry.give
                val name = give.playerName.take(QueuedKeyGive.MAX_PLAYER_NAME_LENGTH)
                val id = tx.insert(INSERT_HELD_QUEUED_KEY_GIVE, "id") {
                    it.uuid(give.uuid).text(name).text(give.crateId).intValue(give.amount).bool(give.silent)
                        .text(give.transactionId).time(now).text(claimId.takeIf { entry.held })
                        .text(serverId.takeIf { entry.held }).time(now.takeIf { entry.held })
                }
                give.copy(
                    playerName = name,
                    createdAt = now,
                    id = id,
                    heldBy = serverId.takeIf { entry.held },
                    heldSince = now.takeIf { entry.held },
                )
            }
            insertKeyGives(tx, recorded.mapNotNull { it.record })
            stored
        }
    }

    override suspend fun cancelKeyDelivery(id: Long, claimId: String, delivery: KeyDelivery): Boolean = write { tx ->
        if (tx.update("DELETE FROM queued_key_gives WHERE id = ? AND claim_id = ?") { it.integer(id).text(claimId) } != 1) {
            return@write false
        }
        tx.update("DELETE FROM key_deliveries WHERE transaction_id = ? AND uuid = ? AND crate_id = ?") {
            it.text(delivery.transactionId).uuid(delivery.uuid).text(delivery.crateId)
        }
        true
    }

    override suspend fun hasQueuedKeyGives(uuid: UUID): Boolean = read { tx ->
        tx.queryOne(
            "SELECT COUNT(*) AS queued FROM queued_key_gives WHERE uuid = ? AND claim_id IS NULL",
            { it.uuid(uuid) },
            { it.long("queued") },
        ).orElse(0L) > 0
    }

    override suspend fun takeQueuedKeyGives(uuid: UUID, claimId: String, serverId: String): List<QueuedKeyGive> = write { tx ->
        val taken = tx.update(
            "UPDATE queued_key_gives SET claim_id = ?, claim_server = ?, claimed_at = ? WHERE uuid = ? AND claim_id IS NULL",
        ) { it.text(claimId).text(serverId).time(tx.now()).uuid(uuid) }
        if (taken == 0) return@write emptyList()
        tx.query(
            "SELECT $QUEUED_KEY_GIVE_COLUMNS FROM queued_key_gives WHERE uuid = ? AND claim_id = ? ORDER BY created_at, id",
            { it.uuid(uuid).text(claimId) },
            { it.toQueuedKeyGive() },
        )
    }

    override suspend fun settleQueuedKeyGive(id: Long, claimId: String, virtualKeys: Int, record: KeyGiveRecord?): Boolean = write { tx ->
        val give = tx.queryOne(
            "SELECT $QUEUED_KEY_GIVE_COLUMNS FROM queued_key_gives WHERE id = ? AND claim_id = ?" + tx.dialect().forUpdate(),
            { it.integer(id).text(claimId) },
            { it.toQueuedKeyGive() },
        ).orElse(null) ?: return@write false
        if (tx.update("DELETE FROM queued_key_gives WHERE id = ? AND claim_id = ?") { it.integer(id).text(claimId) } != 1) {
            return@write false
        }
        if (virtualKeys > 0) {
            tx.update(tx.dialect().insertOrIgnore("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE)) {
                it.uuid(give.uuid).text(give.crateId).intValue(0)
            }
            tx.update(ADD_VIRTUAL_KEYS) {
                val delta = virtualKeys.toLong()
                it.integer(delta).integer(delta).integer(delta).uuid(give.uuid).text(give.crateId)
            }
        }
        if (record != null) insertKeyGives(tx, listOf(record))
        true
    }

    override suspend fun releaseQueuedKeyGive(id: Long, claimId: String, record: KeyGiveRecord?): Boolean = write { tx ->
        val released = tx.update(
            "UPDATE queued_key_gives SET claim_id = NULL, claim_server = NULL, claimed_at = NULL WHERE id = ? AND claim_id = ?",
        ) { it.integer(id).text(claimId) } > 0
        if (released && record != null) insertKeyGives(tx, listOf(record))
        released
    }

    override suspend fun listHeldKeyGives(limit: Int, heldBefore: Instant): List<QueuedKeyGive> = read { tx ->
        tx.query(
            "SELECT $QUEUED_KEY_GIVE_COLUMNS FROM queued_key_gives WHERE claim_id IS NOT NULL AND claimed_at < ? " +
                "ORDER BY claimed_at DESC, id DESC LIMIT ?",
            { it.time(heldBefore).intValue(limit.coerceIn(1, 500)) },
            { it.toQueuedKeyGive() },
        )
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
            tx.update(tx.dialect().upsert("pity", PITY_COLUMNS, PLAYER_CRATE, listOf("count"))) {
                it.uuid(uuid).text(crateId).intValue(count.coerceAtLeast(0))
            }
        }
    }

    override suspend fun incrementPityCount(uuid: UUID, crateId: String): Int = write { tx ->
        tx.update(tx.dialect().insertOrIgnore("pity", PITY_COLUMNS, PLAYER_CRATE)) {
            it.uuid(uuid).text(crateId).intValue(0)
        }
        tx.update(INCREMENT_PITY) { it.uuid(uuid).text(crateId) }
        tx.queryOne(
            "SELECT count FROM pity WHERE uuid = ? AND crate_id = ?",
            { it.uuid(uuid).text(crateId) },
            { it.int("count") },
        ).orElseThrow()
    }

    override suspend fun logOpen(uuid: UUID, crateId: String, prizeId: String, prizeName: String, keyType: KeyType) {
        write { tx ->
            tx.update(INSERT_OPEN_LOG) {
                it.uuid(uuid).text(crateId).text(prizeId).text(prizeName).text(keyType.serialized).time(tx.now()).text(null)
            }
        }
    }

    override suspend fun addPendingPrize(uuid: UUID, crateId: String, prizeId: String, remaining: PendingParts?) {
        write { tx ->
            tx.update("INSERT INTO pending_prizes (uuid, crate_id, prize_id, created_at, remaining) VALUES (?, ?, ?, ?, ?)") {
                it.uuid(uuid).text(crateId).text(prizeId).time(tx.now()).text(PendingJson.write(remaining))
            }
        }
    }

    override suspend fun addPendingSnapshot(
        uuid: UUID,
        crateId: String,
        prizeId: String,
        snapshot: PrizeSnapshot,
        operationId: String?,
    ) {
        write { tx ->
            tx.update(INSERT_PENDING) {
                it.uuid(uuid).text(crateId).text(prizeId).time(tx.now()).text(null).text(SnapshotJson.write(snapshot))
                    .text(operationId).bool(false)
            }
        }
    }

    override suspend fun getPendingPrizes(uuid: UUID): List<PendingPrize> = read { tx ->
        tx.query(
            "SELECT $PENDING_COLUMNS FROM pending_prizes WHERE uuid = ? AND claim_id IS NULL ORDER BY created_at, id",
            { it.uuid(uuid) },
            { it.toPendingPrize() },
        )
    }

    override suspend fun takePendingPrizes(uuid: UUID, ids: Collection<Long>, claimId: String, serverId: String) {
        if (ids.isEmpty()) return
        write { tx ->
            // Rows are taken in ascending id order, so two takes that share rows lock them in the same order.
            for (id in ids.toSortedSet()) {
                val taken = tx.update(
                    "UPDATE pending_prizes SET claim_id = ?, claim_server = ?, claimed_at = ? " +
                        "WHERE id = ? AND uuid = ? AND claim_id IS NULL",
                ) { it.text(claimId).text(serverId).time(tx.now()).integer(id).uuid(uuid) }
                if (taken != 1) throw PendingPrizeTakenException(id)
            }
        }
    }

    override suspend fun startPendingClaim(uuid: UUID, claimId: String, owed: PendingPrize, part: ClaimPart) {
        write { tx ->
            val holder = tx.queryOne(
                "SELECT claim_id FROM pending_prizes WHERE id = ? AND uuid = ?" + tx.dialect().forUpdate(),
                { it.integer(owed.id).uuid(uuid) },
                { it.text("claim_id").orEmpty() },
            ).orElse(null)
            if (holder != claimId) throw PendingPrizeTakenException(owed.id)
            tx.update(
                "UPDATE pending_prizes SET claim_part = ?, remaining = ?, snapshot = ?, outcome_unknown = ? WHERE id = ?",
            ) {
                it.text(part.name).text(PendingJson.write(owed.remaining)).text(SnapshotJson.write(owed.snapshot))
                    .bool(owed.outcomeUnknown).integer(owed.id)
            }
        }
    }

    override suspend fun settleClaim(
        uuid: UUID,
        claimId: String,
        taken: Collection<Long>,
        kept: List<PendingPrize>,
        closed: List<ClosedOperation>,
    ) {
        if (taken.isEmpty() && kept.isEmpty() && closed.isEmpty()) return
        write { tx ->
            for (id in taken.toSortedSet()) {
                val removed = tx.update("DELETE FROM pending_prizes WHERE id = ? AND uuid = ? AND claim_id = ?") {
                    it.integer(id).uuid(uuid).text(claimId)
                }
                if (removed != 1) throw PendingPrizeTakenException(id)
            }
            for (entry in kept) {
                tx.update(INSERT_PENDING) {
                    it.uuid(uuid).text(entry.crateId).text(entry.prizeId).time(entry.createdAt)
                        .text(PendingJson.write(entry.remaining)).text(SnapshotJson.write(entry.snapshot))
                        .text(entry.operationId).bool(entry.outcomeUnknown)
                }
            }
            for (operation in closed) {
                val steps = tx.queryOne(
                    "SELECT delivery_steps FROM open_operations WHERE operation_id = ?" + tx.dialect().forUpdate(),
                    { it.text(operation.operationId) },
                    { ReceiptJson.steps(it.text("delivery_steps")) },
                ).orElse(null) ?: continue
                val settled = if (operation.unknown) DeliveryStepStatus.ATTEMPTED else DeliveryStepStatus.CONFIRMED
                val claimed = steps.map { step ->
                    if (step.status == DeliveryStepStatus.PENDING) step.copy(status = settled) else step
                }
                val complete = claimed.all { it.status == DeliveryStepStatus.CONFIRMED }
                val state = if (complete) OpenOperationState.DELIVERED else OpenOperationState.RECOVERABLE
                tx.update(
                    "UPDATE open_operations SET state = ?, delivery_steps = ?, updated_at = ? WHERE operation_id = ?",
                ) {
                    it.text(state.name).text(ReceiptJson.steps(claimed)).time(tx.now()).text(operation.operationId)
                }
                val message = when {
                    operation.unknown -> CLAIMED_UNKNOWN_STEP
                    complete -> CLAIMED_STEP
                    else -> CLAIMED_INCOMPLETE_STEP
                }
                tx.update(INSERT_STEP) {
                    it.text(operation.operationId).text(state.name).text(message).time(tx.now())
                }
            }
        }
    }

    override suspend fun recoverPendingClaims(serverId: String, runningPrefix: String): List<RecoveredClaim> = write { tx ->
        val held = tx.query(
            "SELECT uuid, claim_id, claim_part, $PENDING_COLUMNS FROM pending_prizes " +
                "WHERE claim_server = ? AND claim_id IS NOT NULL AND claim_id <> ? ORDER BY id" + tx.dialect().forUpdate(),
            { it.text(serverId).text(UNKNOWN_CLAIM) },
            { row ->
                HeldClaim(
                    row.playerId("uuid"),
                    row.text("claim_id").orEmpty(),
                    row.text("claim_part"),
                    row.toPendingPrize(),
                )
            },
        ).filterNot { it.claimId.startsWith(runningPrefix) }
        held.flatMap { claim ->
            val prize = claim.prize
            if (claim.part == null) {
                tx.update("UPDATE pending_prizes SET claim_id = NULL, claim_server = NULL, claimed_at = NULL WHERE id = ?") {
                    it.integer(prize.id)
                }
                prize.operationId?.let { recoveryStep(tx, it, CLAIM_RELEASED_STEP) }
                return@flatMap listOf(RecoveredClaim(claim.uuid, prize, unknown = false))
            }
            val split = ClaimPart.entries.firstOrNull { it.name == claim.part }?.let { prize.splitAt(it) }
            val started = split?.first ?: prize
            val rest = split?.second?.takeUnless { it.owesNothing() }
            tx.update("UPDATE pending_prizes SET claim_id = ?, claim_part = NULL, remaining = ?, snapshot = ? WHERE id = ?") {
                it.text(UNKNOWN_CLAIM).text(PendingJson.write(started.remaining)).text(SnapshotJson.write(started.snapshot))
                    .integer(prize.id)
            }
            rest?.let { owed ->
                tx.update(INSERT_PENDING) {
                    it.uuid(claim.uuid).text(owed.crateId).text(owed.prizeId).time(owed.createdAt)
                        .text(PendingJson.write(owed.remaining)).text(SnapshotJson.write(owed.snapshot))
                        .text(owed.operationId).bool(owed.outcomeUnknown)
                }
            }
            prize.operationId?.let { operationId ->
                recoveryStep(tx, operationId, CLAIM_UNKNOWN_STEP)
                if (rest != null) recoveryStep(tx, operationId, CLAIM_REST_RELEASED_STEP)
            }
            listOfNotNull(
                RecoveredClaim(claim.uuid, started, unknown = true),
                rest?.let { RecoveredClaim(claim.uuid, it.copy(id = 0), unknown = false) },
            )
        }
    }

    /** Adds the step [message] of startup recovery to the receipt [operationId] of a pending prize. */
    private fun recoveryStep(tx: Tx, operationId: String, message: String) {
        tx.update(INSERT_STEP) {
            it.text(operationId).text(OpenOperationState.RECOVERABLE.name).text(message).time(tx.now())
        }
    }

    /** A pending prize row the claim [claimId] of [uuid] holds, with the part [part] it started last, if any. */
    private data class HeldClaim(val uuid: UUID, val claimId: String, val part: String?, val prize: PendingPrize)

    override suspend fun listUnknownClaims(limit: Int, staleBefore: Instant?): List<RecoveredClaim> = read { tx ->
        val stale = if (staleBefore == null) "" else " OR (claim_id IS NOT NULL AND claimed_at < ?)"
        tx.query(
            "SELECT uuid, claim_id, claim_server, $PENDING_COLUMNS FROM pending_prizes WHERE claim_id = ?$stale " +
                "ORDER BY created_at DESC, id DESC LIMIT ?",
            { params ->
                val bound = params.text(UNKNOWN_CLAIM)
                (staleBefore?.let { bound.time(it) } ?: bound).intValue(limit.coerceIn(1, 500))
            },
            { row ->
                val unknown = row.text("claim_id") == UNKNOWN_CLAIM
                RecoveredClaim(
                    row.playerId("uuid"),
                    row.toPendingPrize(),
                    unknown = unknown,
                    heldBy = if (unknown) null else row.text("claim_server"),
                )
            },
        )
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
     * When the commit fails and whether it was written is not known, SQLite reads the receipt back behind it on the
     * writer connection and returns it when it is stored; otherwise the write failed and its failure is thrown.
     *
     * @throws OpenOperationUnknownException on MySQL, MariaDB and PostgreSQL when whether the commit was written is not
     *     known
     */
    override suspend fun recordOpenOperation(create: OpenOperationCreate, debitVirtualKeys: Boolean): OpenOperation? =
        writeReceipt(create.operationId, { it }) { tx ->
            if (debitVirtualKeys && create.keysDebited > 0) {
                val debited = tx.update(CONSUME_VIRTUAL_KEYS) {
                    it.intValue(create.keysDebited).uuid(create.uuid).text(create.crateId).intValue(create.keysDebited)
                }
                if (debited == 0) return@writeReceipt null
            }
            val now = Instant.ofEpochMilli(tx.now().toEpochMilli())
            val reservations = ReceiptJson.reservations(create.limitReservations)
            tx.update(INSERT_OPERATION) {
                it.text(create.operationId).text(create.requestId).uuid(create.uuid).text(create.crateId)
                    .text(create.keyType.serialized).text(create.state.name).text(null).text(create.errorMessage)
                    .time(now).time(now)
                    .text(create.playerName).text(create.contentHash).intValue(create.selectorVersion)
                    .intValue(create.keysDebited).money(BigDecimal.ZERO).text(reservations).text(create.serverId)
            }
            tx.update(INSERT_STEP) { it.text(create.operationId).text(create.state.name).text(create.step).time(now) }
            OpenOperation(
                operationId = create.operationId,
                requestId = create.requestId,
                uuid = create.uuid,
                crateId = create.crateId,
                keyType = create.keyType,
                state = create.state,
                prizeId = null,
                errorMessage = create.errorMessage,
                createdAt = now,
                updatedAt = now,
                playerName = create.playerName,
                contentHash = create.contentHash,
                selectorVersion = create.selectorVersion,
                keysDebited = create.keysDebited,
                amountCharged = BigDecimal.ZERO.setScale(MoneyColumn.SCALE),
                limitReservations = create.limitReservations,
                serverId = create.serverId,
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

    override suspend fun updateOpenReceipt(operationId: String, update: OpenReceiptUpdate): OpenOperation = write { tx ->
        tx.update(UPDATE_RECEIPT) {
            it.money(update.amountCharged).intValue(update.pityBefore).intValue(update.pityAfter)
                .text(update.rollValue?.toString()).integer(update.rollSeed).text(update.effectiveChance?.toString())
                .text(update.deliverySteps?.let(ReceiptJson::steps)).text(SnapshotJson.write(update.prizeSnapshot))
                .time(tx.now()).text(operationId)
        }
        tx.queryOne(
            "SELECT $OPERATION_COLUMNS FROM open_operations WHERE operation_id = ?",
            { it.text(operationId) },
            { it.toOpenOperation() },
        ).orElseThrow { NoSuchElementException("no open operation $operationId") }
    }

    override suspend fun advanceOpenOperation(
        operationId: String,
        from: Set<OpenOperationState>,
        transition: OpenTransition,
    ): OpenOperation {
        val statuses = transition.stepStatuses
        val written = { stored: OpenOperation ->
            if (statuses.isEmpty()) {
                stored.state == transition.to &&
                    (transition.update.deliverySteps == null || stored.deliverySteps == transition.update.deliverySteps)
            } else {
                stored.state in setOf(transition.to, OpenOperationState.DELIVERED) &&
                    statuses.all { (position, status) -> stored.deliverySteps.getOrNull(position)?.status == status }
            }
        }
        return writeReceipt(operationId, { stored -> stored.takeIf(written) }) { tx ->
            val current = selectOperation(tx, operationId, lock = true)
            if (current == null || current.state !in from) {
                throw OpenOperationMovedException(operationId, from, current?.state)
            }
            transition.unchangedFrom?.let { read ->
                val sameCharge = when {
                    read.amountCharged == null || current.amountCharged == null -> read.amountCharged == current.amountCharged
                    else -> read.amountCharged.compareTo(current.amountCharged) == 0
                }
                if (read.deliverySteps != current.deliverySteps || !sameCharge) {
                    throw OpenOperationMovedException(operationId, from, current.state, changed = true)
                }
            }
            val update = transition.update
            val steps = if (statuses.isEmpty()) {
                update.deliverySteps
            } else {
                current.deliverySteps.mapIndexed { position, step -> statuses[position]?.let { step.copy(status = it) } ?: step }
            }
            val state = if (statuses.isNotEmpty() && steps.orEmpty().all { it.status == DeliveryStepStatus.CONFIRMED }) {
                OpenOperationState.DELIVERED
            } else {
                transition.to
            }
            tx.update(ADVANCE_OPERATION) {
                it.text(state.name).text(transition.prizeId).text(transition.errorMessage)
                    .money(update.amountCharged).intValue(update.pityBefore).intValue(update.pityAfter)
                    .text(update.rollValue?.toString()).integer(update.rollSeed).text(update.effectiveChance?.toString())
                    .text(steps?.let(ReceiptJson::steps)).text(SnapshotJson.write(update.prizeSnapshot))
                    .time(tx.now()).text(operationId)
            }
            if (transition.creditVirtualKeys > 0) {
                tx.update(tx.dialect().insertOrIgnore("virtual_keys", VIRTUAL_KEY_COLUMNS, PLAYER_CRATE)) {
                    it.uuid(current.uuid).text(current.crateId).intValue(0)
                }
                tx.update(ADD_VIRTUAL_KEYS) {
                    val delta = transition.creditVirtualKeys.toLong()
                    it.integer(delta).integer(delta).integer(delta).uuid(current.uuid).text(current.crateId)
                }
            }
            transition.openLog?.let { entry ->
                tx.update(INSERT_OPEN_LOG) {
                    it.uuid(current.uuid).text(current.crateId).text(entry.prizeId).text(entry.prizeName)
                        .text(entry.keyType.serialized).time(tx.now()).text(operationId)
                }
            }
            transition.pending?.let { snapshot ->
                tx.update(INSERT_PENDING) {
                    it.uuid(current.uuid).text(current.crateId).text(transition.prizeId ?: current.prizeId.orEmpty())
                        .time(tx.now()).text(null).text(SnapshotJson.write(snapshot)).text(operationId).bool(false)
                }
            }
            transition.step?.let { step ->
                tx.update(INSERT_STEP) { it.text(operationId).text(state.name).text(step).time(tx.now()) }
            }
            checkNotNull(selectOperation(tx, operationId, lock = false))
        }
    }

    override suspend fun listOpenOperations(
        states: Set<OpenOperationState>,
        before: Instant,
        serverId: String,
    ): List<OpenOperation> {
        if (states.isEmpty()) return emptyList()
        val marks = states.joinToString(", ") { "?" }
        return read { tx ->
            tx.query(
                "SELECT $OPERATION_COLUMNS FROM open_operations WHERE state IN ($marks) AND updated_at < ? " +
                    "AND server_id = ? ORDER BY updated_at, operation_id",
                { params ->
                    states.fold(params) { bound, state -> bound.text(state.name) }.time(before).text(serverId)
                },
                { it.toOpenOperation() },
            )
        }
    }

    override suspend fun listUnknownOpenOperations(limit: Int, staleBefore: Instant?): List<OpenOperation> = read { tx ->
        val unfinished = OpenOperationState.UNFINISHED.joinToString(", ") { "?" }
        val stale = if (staleBefore == null) "" else " OR updated_at < ?"
        tx.query(
            "SELECT $OPERATION_COLUMNS FROM open_operations WHERE state = ? OR (state <> ? AND delivery_steps LIKE ?) " +
                "OR (state IN ($unfinished) AND (server_id IS NULL$stale)) ORDER BY updated_at DESC LIMIT ?",
            { params ->
                val bound = params.text(OpenOperationState.UNKNOWN.name).text(OpenOperationState.PRIZE_SELECTED.name)
                    .text(ATTEMPTED_STEP_PATTERN)
                val states = OpenOperationState.UNFINISHED.fold(bound) { next, state -> next.text(state.name) }
                (staleBefore?.let { states.time(it) } ?: states).intValue(limit.coerceIn(1, 500))
            },
            { it.toOpenOperation() },
        )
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

    override suspend fun listReceipts(filter: ReceiptFilter, offset: Int, limit: Int): ReceiptPage = read { tx ->
        val conditions = mutableListOf<String>()
        val binders = mutableListOf<(Params) -> Unit>()
        when {
            filter.uuid != null -> {
                conditions += "uuid = ?"
                binders += { it.uuid(filter.uuid) }
            }
            filter.playerName != null -> {
                conditions += "LOWER(player_name) = ?"
                binders += { it.text(filter.playerName.lowercase(Locale.ROOT)) }
            }
        }
        filter.crateId?.let { crateId ->
            conditions += "crate_id = ?"
            binders += { it.text(crateId) }
        }
        if (filter.states.isNotEmpty()) {
            conditions += "state IN (${filter.states.joinToString(", ") { "?" }})"
            filter.states.forEach { state -> binders += { it.text(state.name) } }
        }
        filter.createdFrom?.let { from ->
            conditions += "created_at >= ?"
            binders += { it.time(from) }
        }
        filter.createdBefore?.let { before ->
            conditions += "created_at < ?"
            binders += { it.time(before) }
        }
        val where = if (conditions.isEmpty()) "" else " WHERE " + conditions.joinToString(" AND ")
        val filtered = Tx.Binder { params -> binders.forEach { it(params) } }
        val totals = tx.queryOne(
            "SELECT COUNT(*) AS receipts, SUM(CASE WHEN state IN (?, ?, ?, ?) THEN 0 ELSE keys_debited END) AS kept, " +
                "SUM(CASE WHEN state IN (?, ?) THEN keys_debited ELSE 0 END) AS unknown_keys FROM open_operations$where",
            { params ->
                params.text(OpenOperationState.FAILED.name).text(OpenOperationState.REFUNDING.name)
                    .text(OpenOperationState.CREATED.name).text(OpenOperationState.UNKNOWN.name)
                    .text(OpenOperationState.CREATED.name).text(OpenOperationState.UNKNOWN.name)
                filtered.bind(params)
            },
            { Triple(it.integer("receipts") ?: 0L, it.integer("kept") ?: 0L, it.integer("unknown_keys") ?: 0L) },
        ).orElse(Triple(0L, 0L, 0L))
        val receipts = tx.query(
            "SELECT $OPERATION_COLUMNS FROM open_operations$where ORDER BY created_at DESC, operation_id DESC LIMIT ? OFFSET ?",
            { params ->
                filtered.bind(params)
                params.intValue(limit.coerceIn(1, 500)).intValue(offset.coerceAtLeast(0))
            },
            { it.toOpenOperation() },
        )
        ReceiptPage(receipts, totals.first.toInt(), totals.second, totals.third)
    }

    override suspend fun findReceipts(id: String, limit: Int): List<OpenOperation> {
        if (id.isEmpty()) return emptyList()
        return read { tx ->
            selectOperation(tx, id, lock = false)?.let { return@read listOf(it) }
            val pattern = id.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"
            tx.query(
                "SELECT $OPERATION_COLUMNS FROM open_operations WHERE operation_id LIKE ? ESCAPE '!' " +
                    "ORDER BY created_at DESC, operation_id DESC LIMIT ?",
                { it.text(pattern).intValue(limit.coerceIn(1, 100)) },
                { it.toOpenOperation() },
            )
        }
    }

    override suspend fun listReceiptSteps(operationId: String, limit: Int): List<ReceiptStep> = read { tx ->
        tx.query(
            "SELECT state, message, created_at FROM open_operation_steps WHERE operation_id = ? ORDER BY created_at, id LIMIT ?",
            { it.text(operationId).intValue(limit.coerceIn(1, 500)) },
            { ReceiptStep(it.string("state"), it.text("message"), it.instant("created_at")) },
        )
    }

    override suspend fun listOpenHistory(uuid: UUID, limit: Int): List<OpenHistoryEntry> = read { tx ->
        tx.query(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE uuid = ? AND $DELIVERY_ENDED ORDER BY opened_at DESC, id DESC LIMIT ?",
            { it.uuid(uuid).text(SELECTED).intValue(limit.coerceIn(1, 200)) },
            { it.toOpenHistoryEntry() },
        )
    }

    override suspend fun getLatestOpen(crateId: String): GlobalOpenHistoryEntry? = read { tx ->
        tx.queryOne(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE crate_id = ? AND $DELIVERY_ENDED " +
                "ORDER BY opened_at DESC, id DESC LIMIT 1",
            { it.text(crateId).text(SELECTED) },
            { it.toGlobalOpenHistoryEntry() },
        ).orElse(null)
    }

    override suspend fun getLatestOpen(uuid: UUID, crateId: String): OpenHistoryEntry? = read { tx ->
        tx.queryOne(
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE uuid = ? AND crate_id = ? AND $DELIVERY_ENDED " +
                "ORDER BY opened_at DESC, id DESC LIMIT 1",
            { it.uuid(uuid).text(crateId).text(SELECTED) },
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
            "SELECT $OPEN_LOG_COLUMNS FROM open_log WHERE crate_id = ? AND $DELIVERY_ENDED " +
                "ORDER BY opened_at DESC, id DESC LIMIT ?",
            { it.text(crateId).text(SELECTED).intValue(limit.coerceIn(1, 100)) },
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

    override suspend fun removeCrateAnchors(crateId: String, worldKeys: Set<String>): CrateAnchorRemoval = write { tx ->
        // The crate id and the world key are compared here as well, so the result is exact whatever the collation
        // of the columns.
        val (inWorlds, kept) = tx.query(
            "SELECT $ANCHOR_COLUMNS FROM crate_anchors WHERE crate_id = ? ORDER BY created_at, id",
            { it.text(crateId) },
            { it.toCrateAnchor() },
        )
            .filter { it.crateId == crateId }
            .partition { it.worldKey in worldKeys }
        val removed = inWorlds.filter { anchor ->
            tx.update("DELETE FROM crate_anchors WHERE world_key = ? AND x = ? AND y = ? AND z = ? AND crate_id = ?") {
                it.text(anchor.worldKey).intValue(anchor.x).intValue(anchor.y).intValue(anchor.z).text(crateId)
            } > 0
        }
        CrateAnchorRemoval(removed = removed, kept = kept)
    }

    override suspend fun listCrateAnchors(): List<CrateAnchor> = read { tx ->
        tx.query("SELECT $ANCHOR_COLUMNS FROM crate_anchors ORDER BY created_at, id", Tx.Binder.NONE) {
            it.toCrateAnchor()
        }
    }

    private suspend fun <T> read(work: (Tx) -> T): T = onStorage({ readsHeld }) { it.read(TxWork { work(it) }) }

    /**
     * Runs [work], a write of the receipt [operationId], through [write]. When its commit fails with
     * [CommitUnknownException] and [readsBackUnknownCommits] is true, the receipt is read back through [Storage.async],
     * which on SQLite runs behind the write on the one writer connection: [applied] gives the result of a write that
     * was stored from the receipt read, or null when it was not, and the write then fails with the commit failure as
     * its cause. When [readsBackUnknownCommits] is false, or the read back fails, it fails with
     * [OpenOperationUnknownException].
     */
    private suspend fun <T : Any?> writeReceipt(
        operationId: String,
        applied: (OpenOperation) -> T?,
        work: (Tx) -> T,
    ): T = try {
        write(work)
    } catch (unknown: CommitUnknownException) {
        if (!readsBackUnknownCommits) throw OpenOperationUnknownException(operationId, unknown)
        val stored = try {
            write { tx -> selectOperation(tx, operationId, lock = false) }
        } catch (unread: Exception) {
            if (unread is CancellationException) throw unread
            unknown.addSuppressed(unread)
            throw OpenOperationUnknownException(operationId, unknown)
        }
        stored?.let(applied)
            ?: throw IllegalStateException("The write of open operation $operationId was read back and not stored", unknown)
    }

    private fun selectOperation(tx: Tx, operationId: String, lock: Boolean): OpenOperation? = tx.queryOne(
        "SELECT $OPERATION_COLUMNS FROM open_operations WHERE operation_id = ?" + if (lock) tx.dialect().forUpdate() else "",
        { it.text(operationId) },
        { it.toOpenOperation() },
    ).orElse(null)

    private suspend fun <T> write(work: (Tx) -> T): T =
        withContext(NonCancellable) { onStorage({ writesHeld }) { it.async(TxWork { work(it) }) } }

    /**
     * The result of the future [submit] gives for the running storage. It first waits for the gate [held] gives, which
     * a running restore sets, to complete, and submits again on the storage a restore left running when the restore
     * closed the storage it submitted to before the work ran, which [RejectedExecutionException] tells.
     */
    private suspend fun <T> onStorage(
        held: () -> CompletableDeferred<Unit>?,
        submit: (Storage) -> CompletableFuture<T>,
    ): T {
        while (true) {
            held()?.await()
            // A restore sets storage before it clears its gates, so the two are read in the opposite order.
            val current = storage
            if (current == null) {
                if (held() == null && storage == null) throw IllegalStateException(NOT_RUNNING)
                continue
            }
            try {
                return submit(current).await()
            } catch (refused: RejectedExecutionException) {
                if (held() == null && storage === current) throw refused
            }
        }
    }

    private fun opened(started: Storage) {
        storage = started
        driverRead = started.read(TxWork { it.driverNameAndVersion() })
    }

    /** The steps of [restore], on a thread of [Dispatchers.IO] in a [NonCancellable] context. */
    private suspend fun replaceWith(backup: Path): RestoreResult {
        val current = storage
        if (closed || current == null) return RestoreResult.Stopped(IllegalStateException(NOT_RUNNING))
        val database = plugin.dataPath.resolve(settings.sqliteFile())
        val staged = database.resolveSibling(database.fileName.toString() + STAGED_SUFFIX)
        try {
            stage(backup, staged)
        } catch (failure: Exception) {
            return RestoreResult.NotRestored(failure.discarding(staged))
        }
        val gate = CompletableDeferred<Unit>()
        writesHeld = gate
        try {
            val previous = try {
                current.backup(PRE_RESTORE_LABEL, MANUAL_BACKUP_KEEP).await()
            } catch (failure: Exception) {
                return RestoreResult.NotRestored(failure.discarding(staged))
            }
            readsHeld = gate
            if (!current.close(CLOSE_DRAIN)) {
                val failure = IllegalStateException(
                    "database work was still running ${CLOSE_DRAIN.toSeconds()} seconds after the restore closed " +
                        "storage, so the database was not replaced",
                )
                return startAgainAfter(failure.discarding(staged))
            }
            storage = null
            if (closed) return RestoreResult.Stopped(IllegalStateException(DISABLED_BEFORE_REPLACE).discarding(staged))
            try {
                install(staged, database)
            } catch (failure: Exception) {
                return startAgainAfter(failure.discarding(staged))
            }
            val failure = startAgain() ?: return RestoreResult.Restored(previous)
            try {
                stage(previous, staged)
                install(staged, database)
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback.discarding(staged))
                return RestoreResult.Stopped(failure)
            }
            return startAgainAfter(failure)
        } finally {
            readsHeld = null
            writesHeld = null
            gate.complete(Unit)
        }
    }

    /**
     * Starts storage on the database file as it is, after [failure] left it as it was or put the copy taken before the
     * restore in its place.
     */
    private suspend fun startAgainAfter(failure: Throwable): RestoreResult {
        val again = startAgain() ?: return RestoreResult.NotRestored(failure)
        failure.addSuppressed(again)
        return RestoreResult.Stopped(failure)
    }

    /** Starts storage after a restore closed it. Returns what the start failed with, or null once storage runs. */
    private suspend fun startAgain(): Throwable? {
        if (closed) return IllegalStateException("Slate disabled during the restore, before storage started again")
        val start = open(plugin, errors, settings, clock)
        driverRead = null
        starting = start
        return try {
            opened(start.await())
            null
        } catch (failure: Exception) {
            failure
        }
    }

    /** Copies [source] to [staged], replacing a file left there, and writes the copy through to the disk. */
    private fun stage(source: Path, staged: Path) {
        Files.copy(source, staged, StandardCopyOption.REPLACE_EXISTING)
        FileChannel.open(staged, StandardOpenOption.WRITE).use { it.force(true) }
    }

    /**
     * Deletes the `-wal` and `-shm` files of [database], which belong to the database being replaced, and then moves
     * [staged] over [database] in one step.
     */
    private fun install(staged: Path, database: Path) {
        val name = database.fileName.toString()
        Files.deleteIfExists(database.resolveSibling("$name-wal"))
        Files.deleteIfExists(database.resolveSibling("$name-shm"))
        Files.move(staged, database, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** This failure, after deleting [staged], with a failure of that delete as a suppressed exception. */
    private fun <T : Throwable> T.discarding(staged: Path): T = apply {
        try {
            Files.deleteIfExists(staged)
        } catch (undeleted: IOException) {
            addSuppressed(undeleted)
        }
    }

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
        playerName = text("player_name"),
        contentHash = text("content_hash"),
        selectorVersion = intValue("selector_version"),
        keysDebited = intValue("keys_debited"),
        amountCharged = money("amount_charged"),
        pityBefore = intValue("pity_before"),
        pityAfter = intValue("pity_after"),
        limitReservations = ReceiptJson.reservations(text("limit_reservations")),
        rollValue = text("roll_value")?.toDouble(),
        rollSeed = integer("roll_seed"),
        effectiveChance = text("effective_chance")?.toDouble(),
        deliverySteps = ReceiptJson.steps(text("delivery_steps")),
        prizeSnapshot = SnapshotJson.read(text("prize_snapshot")),
        serverId = text("server_id"),
    )

    private fun Row.toPendingPrize() = PendingPrize(
        crateId = string("crate_id"),
        prizeId = string("prize_id"),
        createdAt = instant("created_at"),
        remaining = PendingJson.read(text("remaining")),
        snapshot = SnapshotJson.read(text("snapshot")),
        operationId = text("operation_id"),
        outcomeUnknown = bool("outcome_unknown") ?: false,
        id = long("id"),
    )

    private fun Row.toQueuedKeyGive() = QueuedKeyGive(
        uuid = playerId("uuid"),
        playerName = string("player_name"),
        crateId = string("crate_id"),
        amount = int("amount"),
        silent = bool("silent") ?: false,
        transactionId = text("transaction_id"),
        createdAt = instant("created_at"),
        id = long("id"),
        heldBy = text("claim_server"),
        heldSince = time("claimed_at"),
    )

    private fun Row.toKeyGiveRecord(): KeyGiveRecord {
        val world = text("drop_world")
        val source = string("give_source")
        return KeyGiveRecord(
            uuid = playerId("uuid"),
            playerName = text("player_name"),
            crateId = string("crate_id"),
            keyType = string("key_type").toKeyType(),
            amount = int("amount"),
            source = KeyGiveSource.of(source),
            transactionId = text("transaction_id"),
            placed = int("placed"),
            dropped = int("dropped"),
            droppedAt = world?.let { KeyDropLocation(it, intValue("drop_x") ?: 0, intValue("drop_y") ?: 0, intValue("drop_z") ?: 0) },
            virtual = int("credited"),
            queued = int("queued"),
            serverId = text("server_id"),
            createdAt = instant("created_at"),
            id = long("id"),
            storedSource = source.takeIf { KeyGiveSource.of(it) == KeyGiveSource.UNKNOWN },
        )
    }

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
            Migration(8, "open_receipts"),
            Migration(9, "pending_parts"),
            Migration(10, "pending_snapshots"),
            Migration(11, "pending_operations"),
            Migration(12, "open_recovery"),
            Migration(13, "key_deliveries"),
            Migration(14, "queued_key_gives"),
            Migration(15, "receipt_audit_indexes"),
            Migration(16, "key_gives"),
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

        /** How long [shutdown] and [restore] wait for the database work already queued. */
        val CLOSE_DRAIN: Duration = Duration.ofSeconds(10)

        /** How many copies [backup] keeps under each label unless it is given another number. */
        const val MANUAL_BACKUP_KEEP = 10

        /** The label of the copy of the database [restore] takes before it replaces the database. */
        const val PRE_RESTORE_LABEL = "pre-restore"

        /** The folder of the plugin's data path that [Storage] writes the copies of a SQLite database into. */
        const val BACKUP_FOLDER = "backups"

        /** What [restore] adds to the name of the database file for the copy it moves over that file. */
        private const val STAGED_SUFFIX = ".restoring"

        private const val NOT_RUNNING = "Slate's storage is not running"

        private const val DISABLED_BEFORE_REPLACE = "Slate disabled during the restore, before the database was replaced"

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
        private val PITY_COLUMNS = listOf("uuid", "crate_id", "count")
        private val KEY_DELIVERY_COLUMNS = listOf("transaction_id", "uuid", "crate_id", "amount", "key_type", "delivered_at")
        private val KEY_DELIVERY_KEY = listOf("transaction_id", "uuid", "crate_id")
        private val KEY_DELIVERY_ORDER: Comparator<KeyDelivery> =
            compareBy<KeyDelivery>({ it.transactionId }, { it.uuid.toString() }, { it.crateId })

        private const val QUEUED_KEY_GIVE_COLUMNS =
            "id, uuid, player_name, crate_id, amount, silent, transaction_id, created_at, claim_server, claimed_at"

        private const val INSERT_QUEUED_KEY_GIVE =
            "INSERT INTO queued_key_gives (uuid, player_name, crate_id, amount, silent, transaction_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)"

        private const val INSERT_HELD_QUEUED_KEY_GIVE =
            "INSERT INTO queued_key_gives (uuid, player_name, crate_id, amount, silent, transaction_id, created_at, " +
                "claim_id, claim_server, claimed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

        private const val KEY_GIVE_COLUMNS =
            "id, uuid, player_name, crate_id, key_type, amount, give_source, transaction_id, placed, dropped, drop_world, " +
                "drop_x, drop_y, drop_z, credited, queued, server_id, created_at"

        private const val INSERT_KEY_GIVE =
            "INSERT INTO key_gives (uuid, player_name, crate_id, key_type, amount, give_source, transaction_id, placed, " +
                "dropped, drop_world, drop_x, drop_y, drop_z, credited, queued, server_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

        /** Adds a whole number to a stored key balance, held between 0 and [Int.MAX_VALUE]. */
        private const val ADD_VIRTUAL_KEYS =
            "UPDATE virtual_keys SET amount = CASE WHEN amount + ? < 0 THEN 0 " +
                "WHEN amount + ? > ${Int.MAX_VALUE} THEN ${Int.MAX_VALUE} ELSE amount + ? END " +
                "WHERE uuid = ? AND crate_id = ?"

        /** Takes a whole number from a stored key balance, leaving 0 when the balance holds fewer. */
        private const val TAKE_VIRTUAL_KEYS =
            "UPDATE virtual_keys SET amount = CASE WHEN amount <= ? THEN 0 ELSE amount - ? END " +
                "WHERE uuid = ? AND crate_id = ?"

        /** Adds 1 to a stored pity count below [Int.MAX_VALUE]. */
        private const val INCREMENT_PITY =
            "UPDATE pity SET count = count + 1 WHERE uuid = ? AND crate_id = ? AND count < ${Int.MAX_VALUE}"

        private const val INSERT_PENDING =
            "INSERT INTO pending_prizes (uuid, crate_id, prize_id, created_at, remaining, snapshot, operation_id, " +
                "outcome_unknown) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"

        /** The step a claim adds to the receipt of a pending prize it gave in full. */
        const val CLAIMED_STEP = "pending prize claimed"

        /** The step a claim adds to the receipt of a pending prize it gave in full, part of it with an unknown outcome. */
        const val CLAIMED_UNKNOWN_STEP = "pending prize claimed, outcome of part of it unknown"

        /**
         * The step a claim adds to the receipt of a pending prize it gave in full when another step of the receipt
         * failed or has an unknown outcome, such as a currency grant that was not paid.
         */
        const val CLAIMED_INCOMPLETE_STEP = "pending prize claimed, rest incomplete"

        private const val INSERT_STEP =
            "INSERT INTO open_operation_steps (operation_id, state, message, created_at) VALUES (?, ?, ?, ?)"

        /** Takes a whole number of keys from a stored key balance that holds at least that many. */
        private const val CONSUME_VIRTUAL_KEYS =
            "UPDATE virtual_keys SET amount = amount - ? WHERE uuid = ? AND crate_id = ? AND amount >= ?"

        private const val OPERATION_COLUMNS =
            "operation_id, request_id, uuid, crate_id, key_type, state, prize_id, error_message, created_at, updated_at, " +
                "player_name, content_hash, selector_version, keys_debited, amount_charged, pity_before, pity_after, " +
                "limit_reservations, roll_value, roll_seed, effective_chance, delivery_steps, prize_snapshot, server_id"

        private const val INSERT_OPERATION =
            "INSERT INTO open_operations (operation_id, request_id, uuid, crate_id, key_type, state, prize_id, " +
                "error_message, created_at, updated_at, player_name, content_hash, selector_version, keys_debited, " +
                "amount_charged, limit_reservations, server_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"

        private const val UPDATE_RECEIPT =
            "UPDATE open_operations SET amount_charged = COALESCE(?, amount_charged), " +
                "pity_before = COALESCE(?, pity_before), pity_after = COALESCE(?, pity_after), " +
                "roll_value = COALESCE(?, roll_value), roll_seed = COALESCE(?, roll_seed), " +
                "effective_chance = COALESCE(?, effective_chance), delivery_steps = COALESCE(?, delivery_steps), " +
                "prize_snapshot = COALESCE(?, prize_snapshot), updated_at = ? WHERE operation_id = ?"

        /** Sets the state of a receipt and each field of a transition that is not null. */
        private const val ADVANCE_OPERATION =
            "UPDATE open_operations SET state = ?, prize_id = COALESCE(?, prize_id), " +
                "error_message = COALESCE(?, error_message), amount_charged = COALESCE(?, amount_charged), " +
                "pity_before = COALESCE(?, pity_before), pity_after = COALESCE(?, pity_after), " +
                "roll_value = COALESCE(?, roll_value), roll_seed = COALESCE(?, roll_seed), " +
                "effective_chance = COALESCE(?, effective_chance), delivery_steps = COALESCE(?, delivery_steps), " +
                "prize_snapshot = COALESCE(?, prize_snapshot), updated_at = ? WHERE operation_id = ?"

        private const val INSERT_OPEN_LOG =
            "INSERT INTO open_log (uuid, crate_id, prize_id, prize_name, key_type, opened_at, operation_id) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)"

        /**
         * True on a row of `open_log` whose receipt is not in the state bound to its parameter, [SELECTED]: a row that
         * names no receipt, or whose receipt is no longer stored, counts as ended.
         */
        private const val DELIVERY_ENDED =
            "NOT EXISTS (SELECT 1 FROM open_operations WHERE open_operations.operation_id = open_log.operation_id " +
                "AND open_operations.state = ?)"

        /** The state of a receipt whose opening has not ended its delivery. */
        private val SELECTED = OpenOperationState.PRIZE_SELECTED.name

        /** What `delivery_steps` holds when a step of the receipt is [DeliveryStepStatus.ATTEMPTED]. */
        private const val ATTEMPTED_STEP_PATTERN = "%\"status\":\"ATTEMPTED\"%"

        private const val PENDING_COLUMNS =
            "id, crate_id, prize_id, created_at, remaining, snapshot, operation_id, outcome_unknown"

        /** The claim id of the part of a pending prize whose claim stopped while giving that part. */
        const val UNKNOWN_CLAIM = "unknown"

        /**
         * The step startup recovery adds to the receipt of a pending prize whose claim stopped while giving a part of it.
         */
        const val CLAIM_UNKNOWN_STEP =
            "$RECOVERED_STEP_PREFIX claim stopped while giving part of the pending prize, outcome of that part unknown"

        /**
         * The step startup recovery adds to the receipt of a pending prize whose claim stopped before it started giving
         * the pending prize, which can be claimed again.
         */
        const val CLAIM_RELEASED_STEP = "$RECOVERED_STEP_PREFIX claim stopped before giving the pending prize, given back to claim"

        /**
         * The step startup recovery adds to the receipt of a pending prize whose claim stopped while giving a part of
         * it, when the rest of it is stored again as a pending prize that can be claimed.
         */
        const val CLAIM_REST_RELEASED_STEP =
            "$RECOVERED_STEP_PREFIX rest of the pending prize after the part of unknown outcome given back to claim"

        private const val OPEN_LOG_COLUMNS = "uuid, crate_id, prize_id, prize_name, key_type, opened_at"

        private const val ANCHOR_COLUMNS = "crate_id, world_key, x, y, z"
    }
}
