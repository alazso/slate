package so.alaz.slate.storage

import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.plugin.configuration.PluginMeta
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Collections
import java.util.HexFormat
import java.util.IdentityHashMap
import java.util.Properties
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.time.Duration.Companion.seconds
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertTrue
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.containers.MariaDBContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import so.alaz.taffy.platform.DiagnosticReport
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings
import so.alaz.taffy.test.CapturedLog
import so.alaz.taffy.test.FaultyDataSource

/** The server images the storage suites run against, the versions taffy-storage's own suites use. */
object DatabaseImages {
    const val MYSQL = "mysql:8.4"
    const val MARIADB = "mariadb:11.4"
    const val POSTGRES = "postgres:17-alpine"

    /** A MySQL server whose root user, with the container's password, creates the databases of the tests. */
    fun mysql(): MySQLContainer<*> {
        val container: MySQLContainer<*> = MySQLContainer<Nothing>(DockerImageName.parse(MYSQL))
        container.withUsername("root")
        return container
    }

    /** A MariaDB server whose root user, with the container's password, creates the databases of the tests. */
    fun mariadb(): MariaDBContainer<*> {
        val container: MariaDBContainer<*> = MariaDBContainer<Nothing>(DockerImageName.parse(MARIADB))
        container.withUsername("root")
        return container
    }

    /** A PostgreSQL server whose user, a superuser, creates the databases of the tests. */
    fun postgres(): PostgreSQLContainer<*> = PostgreSQLContainer<Nothing>(DockerImageName.parse(POSTGRES))
}

/** One database of a storage test. */
interface TestDatabase {
    /** The database it is. */
    val dialect: Dialect

    /** The settings that reach the database. */
    val settings: StorageSettings

    /** A new connection to the database, in autocommit mode, which the caller closes. */
    fun connect(): Connection

    /**
     * A data source whose statements and commits fail on demand, over new connections to the database with the
     * properties [so.alaz.taffy.storage.Storage.start] gives them, for [so.alaz.taffy.storage.Storage.over].
     */
    fun faultyDataSource(): FaultyDataSource

    /** The names of the tables the database holds, in lowercase. */
    fun tables(): Set<String> = connect().use { it.tableNames(dialect) }
}

/** Where a storage suite makes its databases. */
fun interface TestDatabaseSource {
    /** Makes a new, empty database for one test whose plugin data folder is [dataPath]. */
    fun create(dataPath: Path): TestDatabase
}

/** A SQLite database in the file [SQLITE_FILE] of the test's data folder. */
object SqliteTestDatabases : TestDatabaseSource {
    override fun create(dataPath: Path): TestDatabase = object : TestDatabase {
        override val dialect: Dialect = Dialect.SQLITE

        override val settings: StorageSettings = StorageSettings.sqlite(SQLITE_FILE)

        private val url = "jdbc:sqlite:${dataPath.resolve(SQLITE_FILE).toAbsolutePath()}"

        override fun connect(): Connection = DriverManager.getConnection(url)

        override fun faultyDataSource(): FaultyDataSource = FaultyDataSource(url, sqliteProperties())
    }
}

/**
 * Databases on the server of [container]: each test gets a database of its own, created by the container's user,
 * which Slate's storage reaches with that user and [StorageSettings.SslMode.DISABLE].
 */
class ServerTestDatabases(
    private val dialect: Dialect,
    private val container: JdbcDatabaseContainer<*>,
) : TestDatabaseSource {
    override fun create(dataPath: Path): ServerTestDatabase {
        val name = "slate_${NEXT_DATABASE.incrementAndGet()}"
        container.createConnection("").use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        return ServerTestDatabase(dialect, container, name)
    }

    private companion object {
        val NEXT_DATABASE = AtomicInteger()
    }
}

/** The database [name] on the server of [container], reached with the container's user. */
class ServerTestDatabase(
    override val dialect: Dialect,
    private val container: JdbcDatabaseContainer<*>,
    val name: String,
) : TestDatabase {
    private val host = container.host
    private val port = container.firstMappedPort

    override val settings: StorageSettings = StorageSettings.server(
        dialect,
        StorageSettings.Server.of(
            host,
            port,
            name,
            container.username,
            container.password,
            StorageSettings.SslMode.DISABLE,
        ),
    )

    private val url = when (dialect) {
        Dialect.MYSQL -> "jdbc:mysql://$host:$port/$name?sslMode=DISABLED&allowPublicKeyRetrieval=true"
        Dialect.MARIADB -> "jdbc:mariadb://$host:$port/$name"
        Dialect.POSTGRES -> "jdbc:postgresql://$host:$port/$name"
        Dialect.SQLITE -> error("a server database is not SQLite")
    }

    override fun connect(): Connection = DriverManager.getConnection(url, container.username, container.password)

    override fun faultyDataSource(): FaultyDataSource = FaultyDataSource(
        url,
        Properties().apply {
            setProperty("user", container.username)
            setProperty("password", container.password)
        },
    )
}

/** The connection properties of a SQLite database that behaves as [so.alaz.taffy.storage.Storage.start] opens it. */
fun sqliteProperties(): Properties = Properties().apply {
    setProperty("journal_mode", "WAL")
    setProperty("synchronous", "FULL")
    setProperty("busy_timeout", "5000")
    setProperty("foreign_keys", "true")
    setProperty("transaction_mode", "IMMEDIATE")
}

/**
 * A plugin named Slate for storage tests: its data folder is [dataFolder], its logger is [log], and
 * [Plugin.getResource] opens the migration scripts of Slate's main resources.
 */
fun storagePlugin(dataFolder: Path, log: Logger = Logger.getLogger("SlateStorageTest")): Plugin {
    val meta = mockk<PluginMeta> { every { version } returns "0.7.0-test" }
    return mockk {
        every { name } returns "Slate"
        every { pluginMeta } returns meta
        every { dataPath } returns dataFolder
        every { logger } returns log
        every { getResource(any()) } answers {
            TaffyStorage::class.java.classLoader.getResourceAsStream(firstArg<String>())
        }
    }
}

/**
 * Whether this failure, a cause of it or a failure suppressed in it is SQLite's `SQLITE_BUSY`, or one of its extended
 * codes such as `SQLITE_BUSY_SNAPSHOT`, which the SQLite driver names in its message, with `database is locked`.
 */
fun Throwable.isSqliteBusy(): Boolean {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    val queue = ArrayDeque<Throwable>().apply { add(this@isSqliteBusy) }
    while (queue.isNotEmpty()) {
        val failure = queue.removeFirst()
        if (!seen.add(failure)) continue
        val message = failure.message.orEmpty()
        if (message.contains("SQLITE_BUSY") || message.contains("database is locked")) return true
        failure.cause?.let(queue::add)
        queue.addAll(failure.suppressed)
    }
    return false
}

/**
 * Fails when a record of [log], by its message or its throwable, or a failure in [reported] is
 * [SQLITE_BUSY][isSqliteBusy].
 */
fun assertNoSqliteBusy(log: CapturedLog, reported: Collection<Throwable>) {
    val busyRecords = log.records.filter { record ->
        record.message.orEmpty().let { it.contains("SQLITE_BUSY") || it.contains("database is locked") } ||
            record.thrown?.isSqliteBusy() == true
    }
    assertTrue(busyRecords.isEmpty()) {
        busyRecords.joinToString("\n") { "${it.level} ${it.message}: ${it.thrown?.stackTraceToString().orEmpty()}" }
    }
    val busyReports = reported.filter { it.isSqliteBusy() }
    assertTrue(busyReports.isEmpty()) { busyReports.joinToString("\n") { it.stackTraceToString() } }
}

/**
 * The lines of [TaffyStorage.diagnostics] once the `Driver` line no longer reads `being read`, or after 10 seconds.
 */
fun TaffyStorage.diagnosticsOnceDriverRead(): List<DiagnosticReport.Line> {
    val deadline = System.nanoTime() + DRIVER_READ_WAIT.inWholeNanoseconds
    while (true) {
        val lines = diagnostics()
        val reading = lines.any { it.label() == "Driver" && it.value() == "being read" }
        if (!reading || System.nanoTime() > deadline) return lines
        Thread.sleep(10)
    }
}

private val DRIVER_READ_WAIT = 10.seconds

/**
 * The rows of every table of the database, by table name in lowercase. Each row is the text of its values, with a
 * byte array in hexadecimal and `NULL` for a null, and the rows of a table are sorted.
 */
fun TestDatabase.rows(): Map<String, List<List<String>>> = connect().use { it.rows(dialect) }

/** The rows of every table of the database behind this connection, as [TestDatabase.rows] gives them. */
fun Connection.rows(dialect: Dialect): Map<String, List<List<String>>> =
    tableNames(dialect).associateWith { table ->
        createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM $table").use { result ->
                val columns = result.metaData.columnCount
                buildList {
                    while (result.next()) add((1..columns).map { result.getObject(it).asText() })
                }.sortedBy { it.toString() }
            }
        }
    }

private fun Any?.asText(): String = when (this) {
    null -> "NULL"
    is ByteArray -> HexFormat.of().formatHex(this)
    else -> toString()
}

private fun Connection.tableNames(dialect: Dialect): Set<String> = createStatement().use { statement ->
    statement.executeQuery(dialect.listTables()).use { result ->
        buildSet {
            while (result.next()) add(result.getString(1).lowercase())
        }
    }
}
