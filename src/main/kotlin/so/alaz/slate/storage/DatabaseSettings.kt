package so.alaz.slate.storage

import kotlin.time.toJavaDuration
import so.alaz.slate.config.BackupsConfig
import so.alaz.slate.config.DatabaseConfig
import so.alaz.slate.config.DatabaseSslMode
import so.alaz.slate.config.DatabaseType
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

/** The SQLite database file, relative to Slate's data folder. */
const val SQLITE_FILE = "slate.db"

/**
 * The [StorageSettings] of this database config. SQLite keeps its data in [SQLITE_FILE] with Taffy's defaults, and
 * keeps the newest [layoutCopies] of the copies Taffy takes of it before an upgrade of its layout, as
 * [StorageSettings.backupKeep]. MySQL, MariaDB and PostgreSQL connect to [DatabaseConfig.host],
 * [DatabaseConfig.serverPort] and [DatabaseConfig.name] with [DatabaseConfig.sslMode], through a pool of
 * [DatabaseConfig.poolSize] connections that waits up to [DatabaseConfig.connectionTimeout] for one, on
 * [DatabaseConfig.asyncThreads] database threads.
 *
 * @throws IllegalArgumentException for SQLite, if [layoutCopies] is below 0; for MySQL, MariaDB and PostgreSQL, if
 *     the host, port, database name, pool size, connection timeout or number of database threads is out of the range
 *     [StorageSettings] accepts, or there are more database threads than pooled connections. [layoutCopies] is not
 *     read for those.
 */
fun DatabaseConfig.toStorageSettings(layoutCopies: Int = BackupsConfig.DEFAULT_AUTOMATIC_COPIES): StorageSettings {
    val dialect = when (type) {
        DatabaseType.SQLITE -> return StorageSettings.sqlite(SQLITE_FILE).backupKeep(layoutCopies)
        DatabaseType.MYSQL -> Dialect.MYSQL
        DatabaseType.MARIADB -> Dialect.MARIADB
        DatabaseType.POSTGRES -> Dialect.POSTGRES
    }
    require(asyncThreads <= poolSize) {
        "database.async-threads is $asyncThreads; expected no more than database.pool-size, $poolSize"
    }
    val server = StorageSettings.Server.of(host, serverPort, name, user, password, sslMode.toTaffy())
    return StorageSettings.server(dialect, server)
        .pool(StorageSettings.Pool.of(poolSize).connectionTimeout(connectionTimeout.toJavaDuration()))
        .asyncThreads(asyncThreads)
}

private fun DatabaseSslMode.toTaffy(): StorageSettings.SslMode = when (this) {
    DatabaseSslMode.DISABLE -> StorageSettings.SslMode.DISABLE
    DatabaseSslMode.PREFER -> StorageSettings.SslMode.PREFER
    DatabaseSslMode.TRUST -> StorageSettings.SslMode.TRUST
    DatabaseSslMode.VERIFY_FULL -> StorageSettings.SslMode.VERIFY_FULL
}
