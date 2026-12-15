package so.alaz.slate.storage

import kotlin.time.toJavaDuration
import so.alaz.slate.config.DatabaseConfig
import so.alaz.slate.config.DatabaseType
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

/** The SQLite database file, relative to Slate's data folder. */
const val SQLITE_FILE = "slate.db"

/** The number of database threads on a server, unless [DatabaseConfig.poolSize] is smaller. */
private const val SERVER_ASYNC_THREADS = 2

/**
 * The [StorageSettings] of this database config. SQLite keeps its data in [SQLITE_FILE] with Taffy's defaults.
 * PostgreSQL connects to [DatabaseConfig.host], [DatabaseConfig.port] and [DatabaseConfig.name] with
 * [StorageSettings.SslMode.PREFER], through a pool of [DatabaseConfig.poolSize] connections that waits up to
 * [DatabaseConfig.connectionTimeout] for one, on [SERVER_ASYNC_THREADS] database threads or [DatabaseConfig.poolSize]
 * when that is smaller.
 *
 * @throws IllegalArgumentException if the host, port, database name, pool size or connection timeout is out of the
 *     range [StorageSettings] accepts
 */
fun DatabaseConfig.toStorageSettings(): StorageSettings = when (type) {
    DatabaseType.SQLITE -> StorageSettings.sqlite(SQLITE_FILE)
    DatabaseType.POSTGRES -> {
        val server = StorageSettings.Server.of(host, port, name, user, password, StorageSettings.SslMode.PREFER)
        StorageSettings.server(Dialect.POSTGRES, server)
            .pool(StorageSettings.Pool.of(poolSize).connectionTimeout(connectionTimeout.toJavaDuration()))
            .asyncThreads(minOf(SERVER_ASYNC_THREADS, poolSize))
    }
}
