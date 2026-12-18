package so.alaz.slate.config

import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The database Slate keeps its data in, named in `database.type` by [id]. */
enum class DatabaseType(val id: String, val defaultPort: Int) {
    SQLITE("sqlite", 0),
    MYSQL("mysql", 3306),
    MARIADB("mariadb", 3306),
    POSTGRES("postgresql", 5432),
    ;

    /** Whether Slate reaches this database through a server, with the connection keys of `database`. */
    val isServer: Boolean get() = this != SQLITE

    companion object {
        /** The [id] of every type, in the order `config.yml` lists them. */
        val IDS: List<String> = entries.map { it.id }

        /**
         * The type whose [id] is [value] in any letter case, with surrounding whitespace ignored. `postgres`, the
         * name Slate 0.6.0 read, gives [POSTGRES]. Any other value gives null.
         */
        fun parse(value: String): DatabaseType? {
            val id = value.trim().lowercase(Locale.ROOT)
            if (id == "postgres") return POSTGRES
            return entries.firstOrNull { it.id == id }
        }
    }
}

/** Whether the connection to a database server is encrypted, named in `database.ssl-mode` by [id]. */
enum class DatabaseSslMode(val id: String) {
    DISABLE("disable"),
    PREFER("prefer"),
    TRUST("trust"),
    VERIFY_FULL("verify-full"),
    ;

    companion object {
        /** The [id] of every mode, in the order `config.yml` lists them. */
        val IDS: List<String> = entries.map { it.id }

        /** The mode whose [id] is [value] in any letter case, with surrounding whitespace ignored, or null. */
        fun parse(value: String): DatabaseSslMode? {
            val id = value.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.id == id }
        }
    }
}

/**
 * The `database` section of `config.yml`. Every value but [type] is read only for a [DatabaseType.isServer] type.
 *
 * @property port the server's port, or 0 for the [DatabaseType.defaultPort] of [type]
 * @property poolSize the most connections open to the server at once
 * @property connectionTimeout how long database work waits for a free connection before it fails
 * @property asyncThreads the threads that run database work, each holding one connection while it runs
 */
data class DatabaseConfig(
    val type: DatabaseType = DatabaseType.SQLITE,
    val host: String = "localhost",
    val port: Int = 0,
    val name: String = "slate",
    val user: String = "slate",
    val password: String = "",
    val sslMode: DatabaseSslMode = DatabaseSslMode.PREFER,
    val poolSize: Int = 10,
    val connectionTimeout: Duration = 30.seconds,
    val asyncThreads: Int = 2,
) {
    /** The port Slate connects to: [port], or the [DatabaseType.defaultPort] of [type] when [port] is 0. */
    val serverPort: Int get() = if (port == 0) type.defaultPort else port
}
