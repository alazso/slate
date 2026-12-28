package so.alaz.slate.storage

import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.images.builder.Transferable
import so.alaz.taffy.storage.Dialect

/**
 * Dumps of a database on the server of a Testcontainers container, taken and restored with the client tools of the
 * server inside its container: `pg_dump` and `psql` on PostgreSQL, `mysqldump` and `mysql` on MySQL, `mariadb-dump`
 * and `mariadb` on MariaDB. A dump is SQL text in UTF-8 that writes binary values in hexadecimal, so a checkout that
 * changes its line endings to CRLF changes no value; [restore] reads them as LF. The MySQL and MariaDB clients read
 * the password from `MYSQL_PWD` and a dump to restore from standard input, where they stop with a failure at the
 * first statement that fails.
 */
object ServerDumps {
    /** The name of the file an upgrade snapshot keeps the dump of a [dialect] database in. */
    fun fileName(dialect: Dialect): String = when (dialect) {
        Dialect.POSTGRES -> "postgres.sql"
        Dialect.MYSQL -> "mysql.sql"
        Dialect.MARIADB -> "mariadb.sql"
        Dialect.SQLITE -> throw IllegalArgumentException("a SQLite database is kept as its file, $SQLITE_FILE")
    }

    /** The dump of [database], on the server of [container], with no owner and no grants. */
    fun dump(container: JdbcDatabaseContainer<*>, database: ServerTestDatabase): String {
        val user = container.username
        val command = when (database.dialect) {
            Dialect.POSTGRES -> listOf("pg_dump", "--no-owner", "--no-privileges", "-U", user, "-d", database.name)
            Dialect.MYSQL -> withPassword(container, "mysqldump --set-gtid-purged=OFF $DUMP_OPTIONS", user, database.name)
            Dialect.MARIADB -> withPassword(container, "mariadb-dump $DUMP_OPTIONS", user, database.name)
            Dialect.SQLITE -> throw IllegalArgumentException("a SQLite database is not on a server")
        }
        val dumped = container.execInContainer(Charsets.UTF_8, *command.toTypedArray())
        check(dumped.exitCode == 0) { "The ${database.dialect} database ${database.name} could not be dumped: ${dumped.stderr}" }
        return dumped.stdout
    }

    /** Restores [dump] into [database], an empty database on the server of [container]. */
    fun restore(container: JdbcDatabaseContainer<*>, database: ServerTestDatabase, dump: String) {
        val path = "/tmp/${database.name}.sql"
        container.copyFileToContainer(Transferable.of(dump.replace("\r\n", "\n").toByteArray(Charsets.UTF_8)), path)
        val user = container.username
        val command = when (database.dialect) {
            Dialect.POSTGRES -> listOf("psql", "-q", "-v", "ON_ERROR_STOP=1", "-U", user, "-d", database.name, "-f", path)
            Dialect.MYSQL -> withPassword(container, "mysql -u \"$1\" \"$2\" < \"$3\"", user, database.name, path)
            Dialect.MARIADB -> withPassword(container, "mariadb -u \"$1\" \"$2\" < \"$3\"", user, database.name, path)
            Dialect.SQLITE -> throw IllegalArgumentException("a SQLite database is not on a server")
        }
        val restored = container.execInContainer(Charsets.UTF_8, *command.toTypedArray())
        check(restored.exitCode == 0) {
            "The dump could not be restored into the ${database.dialect} database ${database.name}: ${restored.stderr}"
        }
    }

    /** The options of `mysqldump` and `mariadb-dump`, with the user as `$1` and the database as `$2`. */
    private const val DUMP_OPTIONS = "--hex-blob --skip-dump-date --no-tablespaces --single-transaction -u \"$1\" \"$2\""

    /**
     * The command that runs the shell [script] with the password of [container] in `MYSQL_PWD` and [arguments] as `$1`
     * and on, so no argument is read by the shell.
     */
    private fun withPassword(container: JdbcDatabaseContainer<*>, script: String, vararg arguments: String): List<String> =
        listOf("sh", "-c", "MYSQL_PWD=\"\$0\" exec $script", container.password, *arguments)
}
