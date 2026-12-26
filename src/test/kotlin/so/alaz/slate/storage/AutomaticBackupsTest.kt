package so.alaz.slate.storage

import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.config.BackupsConfig
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.storage.AutomaticBackups.Upgrade
import so.alaz.slate.storage.AutomaticBackups.VersionStep
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.Dialect
import so.alaz.taffy.storage.StorageSettings

/** The copies [AutomaticBackups] takes of `config.yml` and the crates folder, and the lines it logs for a server. */
class AutomaticBackupsTest {
    @TempDir
    lateinit var dataPath: Path

    private val clock = SteppedClock(Instant.parse("2026-12-25T12:00:00Z"))

    private val backups: Path get() = dataPath.resolve("backups")

    private val crates: Path get() = dataPath.resolve("crates")

    private val automatic: AutomaticBackups by lazy { AutomaticBackups(dataPath, clock) }

    @Test
    fun `a start with a current config yml and current crate files upgrades nothing and copies nothing`() {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        writeCrate("alpha.yml", CURRENT_CRATE)

        assertNull(automatic.beforeConfigUpgrade(::openShippedConfig))
        assertFalse(Files.exists(backups))
    }

    @Test
    fun `a first start with no config yml and no crate files upgrades nothing`() {
        assertNull(automatic.beforeConfigUpgrade(::openShippedConfig))
        assertFalse(Files.exists(backups))
    }

    @Test
    fun `an older config yml is copied with the crates folder as they were, dot files and subfolders included`() {
        val config = olderConfig(5)
        Files.write(dataPath.resolve("config.yml"), config)
        writeCrate("alpha.yml", CURRENT_CRATE)
        writeCrate("rare/beta.yml", CURRENT_CRATE)
        writeCrate(".currency-conversion", "decimals: 2\n")

        val upgrade = automatic.beforeConfigUpgrade(::openShippedConfig)

        val folder = backups.resolve("before-config-20261225-120000")
        assertEquals(Upgrade(VersionStep(5, 6), emptyList(), folder, keep = 5), upgrade)
        assertArrayEquals(config, Files.readAllBytes(folder.resolve("config.yml")))
        assertEquals(tree(crates), tree(folder.resolve("crates")))
        assertEquals(listOf(folder.name), backups.listDirectoryEntries().map { it.name })
    }

    @Test
    fun `older crate files are upgraded, and one that is not valid yaml or sits in a subfolder that is not read is not`() {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        writeCrate("alpha.yml", CURRENT_CRATE)
        writeCrate("beta.yml", "config-version: 1\nname: Beta\n")
        writeCrate("broken.yml", "config-version: 1\nname: [unclosed\n")
        writeCrate("rare/gamma.yml", "name: Gamma\n")

        val upgrade = automatic.beforeConfigUpgrade(::openShippedConfig)

        assertEquals(null, upgrade?.config)
        assertEquals(listOf("beta.yml"), upgrade?.crateFiles)
        assertEquals(tree(crates), tree(checkNotNull(upgrade?.copy).resolve("crates")))
    }

    @Test
    fun `an older crate file not saved as UTF-8 is not upgraded, so a start with no other upgrade copies nothing`() {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        writeCrate("alpha.yml", CURRENT_CRATE)
        Files.write(crates.resolve("latin1.yml"), "config-version: 1\nname: Caf\u00e9\n".toByteArray(Charsets.ISO_8859_1))

        assertNull(automatic.beforeConfigUpgrade(::openShippedConfig))
        assertFalse(Files.exists(backups))
    }

    @Test
    fun `crate files in subfolders count when crate-scan-recursive is true under its new or its old name`() {
        writeCrate("rare/gamma.yml", "name: Gamma\n")
        for (setting in listOf("crate-scan-recursive", "crateScanRecursive")) {
            Files.writeString(
                dataPath.resolve("config.yml"),
                String(shippedConfig(), Charsets.UTF_8).replace("crate-scan-recursive: false", "$setting: true"),
            )

            assertEquals(listOf("rare/gamma.yml"), automatic.beforeConfigUpgrade(::openShippedConfig)?.crateFiles, setting)
        }
    }

    @Test
    fun `a config yml that is not valid yaml stops the start, so nothing is upgraded or copied`() {
        Files.writeString(dataPath.resolve("config.yml"), "config-version: 1\nmax-bulk-open-amount: [\n")
        writeCrate("beta.yml", "config-version: 1\nname: Beta\n")

        assertNull(automatic.beforeConfigUpgrade(::openShippedConfig))
        assertFalse(Files.exists(backups))
    }

    @Test
    fun `a copy of a label keeps the newest by the time in their names, and leaves other labels and files alone`() {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        writeCrate("alpha.yml", CURRENT_CRATE)
        Files.createDirectories(backups)
        for (name in listOf("before-config-20261201-000000", "before-config-20261224-000000", "before-config-20261101-000000")) {
            Files.createDirectories(backups.resolve(name).resolve("crates"))
            Files.writeString(backups.resolve(name).resolve("crates/old.yml"), "name: Old\n")
        }
        Files.createDirectories(backups.resolve("before-config-20261220-000000.tmp/crates"))
        Files.createDirectories(backups.resolve("before-import-20261101-000000"))
        Files.writeString(backups.resolve("manual-before-config-20261101-000000.db"), "")
        Files.createDirectories(backups.resolve("crates"))

        val copy = automatic.copyFolder(AutomaticBackups.BEFORE_CONFIG, keep = 2)

        assertEquals(backups.resolve("before-config-20261225-120000"), copy)
        assertEquals(
            listOf(
                "before-config-20261224-000000",
                "before-config-20261225-120000",
                "before-import-20261101-000000",
                "crates",
                "manual-before-config-20261101-000000.db",
            ),
            backups.listDirectoryEntries().map { it.name }.sorted(),
        )
    }

    @Test
    fun `a copy taken in the same second as an earlier one of its label replaces it`() {
        writeCrate("alpha.yml", CURRENT_CRATE)
        val first = automatic.copyFolder(AutomaticBackups.BEFORE_IMPORT, keep = 5)
        writeCrate("alpha.yml", "config-version: 2\nname: Changed\n")

        val second = automatic.copyFolder(AutomaticBackups.BEFORE_IMPORT, keep = 5)

        assertEquals(first, second)
        assertEquals(tree(crates), tree(second.resolve("crates")))
        assertEquals(listOf(second.name), backups.listDirectoryEntries().map { it.name })
    }

    @Test
    fun `the copy a start takes before a layout upgrade is the data file that is new or changed since before the start`() {
        Files.createDirectories(backups)
        val old = backups.resolve("data-0.8.0-20261201-000000.db")
        Files.writeString(old, "")
        Files.setLastModifiedTime(old, FileTime.from(Instant.parse("2026-12-01T00:00:00Z")))
        Files.writeString(backups.resolve("manual-admin-20261224-000000.db"), "")
        val before = automatic.layoutCopies()
        assertEquals(setOf(old.name), before.keys)
        assertNull(automatic.layoutCopySince(before))

        val taken = backups.resolve("data-0.9.0-20261225-120000.db")
        Files.writeString(taken, "")

        assertEquals(taken, automatic.layoutCopySince(before))
    }

    @Test
    fun `the start logs the command that restores the copy taken before a layout upgrade`() = runTest {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), StorageSettings.sqlite(SQLITE_FILE))
        val copy = backups.resolve("data-0.9.0-20261225-120000.db")

        val lines = automatic.afterStart(storage, null, copy)

        assertEquals(
            listOf(
                "The database as it was before this start upgraded its layout is $copy. To go back to it, run " +
                    "/slate restore data-0.9.0-20261225-120000.db",
            ),
            lines,
        )
    }

    @Test
    fun `before a start on a database server it logs that the database is backed up with the tools of the server`() =
        runTest {
            val tools = mapOf(
                Dialect.MYSQL to ("MySQL" to "mysqldump"),
                Dialect.MARIADB to ("MariaDB" to "mariadb-dump"),
                Dialect.POSTGRES to ("PostgreSQL" to "pg_dump"),
            )
            for ((dialect, named) in tools) {
                val (database, tool) = named
                val storage = serverStorage(dialect)

                assertEquals(serverLine(database, tool), automatic.beforeStart(storage), database)
                assertEquals(emptyList<String>(), automatic.afterStart(storage, null, null), database)
            }
            assertFalse(Files.exists(backups))
        }

    @Test
    fun `before a start on sqlite it logs no line`() {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), StorageSettings.sqlite(SQLITE_FILE))

        assertNull(automatic.beforeStart(storage))
    }

    @Test
    fun `a config upgrade on postgresql copies config yml and the crates folder and no database`() = runTest {
        Files.write(dataPath.resolve("config.yml"), olderConfig(5))
        writeCrate("alpha.yml", CURRENT_CRATE)
        val upgrade = checkNotNull(automatic.beforeConfigUpgrade(::openShippedConfig))

        val lines = automatic.afterStart(serverStorage(Dialect.POSTGRES), upgrade, null)

        assertEquals(emptyList<String>(), lines)
        assertEquals(listOf("before-config-20261225-120000"), backups.listDirectoryEntries().map { it.name })
    }

    @Test
    fun `a reload copies the crates folder before it upgrades a crate file, and nothing when it upgrades none`() =
        runTest {
            Files.write(dataPath.resolve("config.yml"), shippedConfig())
            writeCrate("alpha.yml", CURRENT_CRATE)
            val storage = serverStorage(Dialect.POSTGRES)

            assertNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))
            assertFalse(Files.exists(backups))

            writeCrate("beta.yml", "config-version: 1\nname: Beta\n")
            val upgrade = checkNotNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))

            val folder = backups.resolve("before-config-20261225-120000")
            assertEquals(Upgrade(null, listOf("beta.yml"), folder, keep = 5), upgrade)
            assertEquals(tree(crates), tree(folder.resolve("crates")))
            assertEquals(listOf(folder.name), backups.listDirectoryEntries().map { it.name })
        }

    @Test
    fun `a reload whose config yml is not valid yaml still copies before it upgrades a crate file, as the settings in effect read them`() =
        runTest {
            val broken = "config-version: 6\ncrate-scan-recursive: [\n"
            Files.writeString(dataPath.resolve("config.yml"), broken)
            writeCrate("alpha.yml", CURRENT_CRATE)
            writeCrate("beta.yml", "config-version: 1\nname: Beta\n")
            writeCrate("rare/gamma.yml", "name: Gamma\n")
            val inEffect = PluginConfig(crateScanRecursive = true, backups = BackupsConfig(automaticCopies = 3))

            val upgrade = automatic.beforeReload(serverStorage(Dialect.POSTGRES), ::openShippedConfig, inEffect)

            val folder = backups.resolve("before-config-20261225-120000")
            assertEquals(Upgrade(null, listOf("beta.yml", "rare/gamma.yml"), folder, keep = 3), upgrade)
            assertEquals(broken, Files.readString(folder.resolve("config.yml")))
            assertEquals(tree(crates), tree(folder.resolve("crates")))
        }

    @Test
    fun `a reload counts crate files in subfolders when crate-scan-recursive is true in the settings in effect only`() =
        runTest {
            Files.write(dataPath.resolve("config.yml"), shippedConfig())
            writeCrate("alpha.yml", CURRENT_CRATE)
            writeCrate("rare/gamma.yml", "name: Gamma\n")
            val storage = serverStorage(Dialect.POSTGRES)

            assertNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))
            assertFalse(Files.exists(backups))

            val upgrade = automatic.beforeReload(storage, ::openShippedConfig, PluginConfig(crateScanRecursive = true))

            assertEquals(listOf("rare/gamma.yml"), upgrade?.crateFiles)
            assertEquals(tree(crates), tree(checkNotNull(upgrade?.copy).resolve("crates")))
        }

    @Test
    fun `crate files read again on their own are copied first only when one of them is of an older layout`() = runTest {
        Files.write(dataPath.resolve("config.yml"), olderConfig(5))
        writeCrate("alpha.yml", CURRENT_CRATE)
        writeCrate("beta.yml", "config-version: 1\nname: Beta\n")
        val outside = dataPath.resolve("delta.yml")
        Files.writeString(outside, "name: Delta\n")
        val storage = serverStorage(Dialect.POSTGRES)
        val inEffect = PluginConfig(backups = BackupsConfig(automaticCopies = 2))

        val unchanged = listOf(crates.resolve("alpha.yml"), outside, crates.resolve("gone.yml"))
        assertNull(automatic.beforeFileReload(storage, unchanged, inEffect))
        assertFalse(Files.exists(backups))

        val upgrade = automatic.beforeFileReload(storage, listOf(crates.resolve("alpha.yml"), crates.resolve("beta.yml")), inEffect)

        val folder = backups.resolve("before-config-20261225-120000")
        assertEquals(Upgrade(null, listOf("beta.yml"), folder, keep = 2), upgrade)
        assertEquals(tree(crates), tree(folder.resolve("crates")))
        assertArrayEquals(olderConfig(5), Files.readAllBytes(folder.resolve("config.yml")))
    }

    @Test
    fun `an import on postgresql copies config yml and the crates folder and prints the server tools line`() = runTest {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        writeCrate("alpha.yml", CURRENT_CRATE)

        val copies = automatic.beforeImport(serverStorage(Dialect.POSTGRES), keep = 5)

        val folder = backups.resolve("before-import-20261225-120000")
        assertNull(copies.database)
        assertEquals(folder, copies.folder)
        assertEquals(
            listOf(
                "config.yml and the crates folder as they were before this import are in $folder. To go back to " +
                    "them, put its files back in $dataPath.",
                serverLine("PostgreSQL", "pg_dump"),
            ),
            copies.lines,
        )
        assertEquals(tree(crates), tree(folder.resolve("crates")))
        assertArrayEquals(shippedConfig(), Files.readAllBytes(folder.resolve("config.yml")))
    }

    @Test
    fun `before-config copies are kept to backups automatic-copies of config yml as each copy is taken`() {
        Files.write(dataPath.resolve("config.yml"), olderConfig(5, automaticCopies = "2"))
        repeat(3) { start ->
            clock.now = clock.now.plusSeconds(3600)
            writeCrate("alpha.yml", "config-version: 2\nname: Alpha $start\n")

            assertEquals(2, automatic.beforeConfigUpgrade(::openShippedConfig)?.keep)
        }

        assertEquals(
            listOf("before-config-20261225-140000", "before-config-20261225-150000"),
            backups.listDirectoryEntries().map { it.name }.sorted(),
        )
    }

    @Test
    fun `a start whose files are as the newest before-config copy holds them takes no other copy`() {
        Files.write(dataPath.resolve("config.yml"), olderConfig(5))
        writeCrate("alpha.yml", CURRENT_CRATE)
        writeCrate("rare/beta.yml", CURRENT_CRATE)
        val first = checkNotNull(automatic.beforeConfigUpgrade(::openShippedConfig)?.copy)

        repeat(3) {
            clock.now = clock.now.plusSeconds(3600)

            assertEquals(first, automatic.beforeConfigUpgrade(::openShippedConfig)?.copy)
        }
        assertEquals(listOf(first.name), backups.listDirectoryEntries().map { it.name })

        writeCrate("rare/beta.yml", "config-version: 2\nname: Changed\n")
        val changed = checkNotNull(automatic.beforeConfigUpgrade(::openShippedConfig)?.copy)

        assertEquals(backups.resolve("before-config-20261225-150000"), changed)
        assertEquals(tree(crates), tree(changed.resolve("crates")))
        assertEquals(listOf(first.name, changed.name), backups.listDirectoryEntries().map { it.name }.sorted())
    }

    @Test
    fun `at a start backups automatic-copies that the settings refuse counts as 5, and one in its range is kept`() {
        val values = mapOf("0" to 5, "1000" to 5, "1" to 1, "12" to 12, "100" to 100, "many" to 5, "2.5" to 5)
        for ((value, keep) in values) {
            Files.write(dataPath.resolve("config.yml"), olderConfig(5, automaticCopies = value))

            assertEquals(keep, automatic.beforeConfigUpgrade(::openShippedConfig)?.keep, value)
        }
        val unset = String(olderConfig(5), Charsets.UTF_8).replace(Regex("(?m)^  automatic-copies: 5\\r?\\n"), "")
        assertFalse(unset.contains("automatic-copies:"))
        Files.writeString(dataPath.resolve("config.yml"), unset)

        assertEquals(5, automatic.beforeConfigUpgrade(::openShippedConfig)?.keep)
    }

    @Test
    fun `at a reload backups automatic-copies that the settings refuse counts as the one in effect`() = runTest {
        val storage = serverStorage(Dialect.POSTGRES)
        val inEffect = PluginConfig(backups = BackupsConfig(automaticCopies = 3))
        val values = mapOf("0" to 3, "1000" to 3, "many" to 3, "12" to 12)
        for ((value, keep) in values) {
            Files.write(dataPath.resolve("config.yml"), olderConfig(5, automaticCopies = value))

            assertEquals(keep, automatic.beforeReload(storage, ::openShippedConfig, inEffect)?.keep, value)
        }
    }

    private fun serverStorage(dialect: Dialect): TaffyStorage = TaffyStorage(
        storagePlugin(dataPath),
        ErrorReports(),
        StorageSettings.server(
            dialect,
            StorageSettings.Server.of("localhost", 5432, "slate", "slate", "", StorageSettings.SslMode.DISABLE),
        ),
    )

    private fun serverLine(database: String, tool: String): String =
        "Slate keeps its data on a $database server and takes no copy of it before an upgrade or an import: back it " +
            "up first with the database server's own tools, such as $tool."

    private fun writeCrate(name: String, text: String) {
        val file = crates.resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
    }

    /** The files under [root], by their path relative to it, with their bytes as text. */
    private fun tree(root: Path): Map<String, String> = Files.walk(root).use { paths ->
        paths.filter { Files.isRegularFile(it) }
            .toList()
            .associate { root.relativize(it).toString().replace('\\', '/') to String(Files.readAllBytes(it), Charsets.UTF_8) }
    }

    private fun olderConfig(version: Int, automaticCopies: String = "5"): ByteArray =
        String(shippedConfig(), Charsets.UTF_8).replace("config-version: 6", "config-version: $version")
            .replace("automatic-copies: 5", "automatic-copies: $automaticCopies")
            .toByteArray(Charsets.UTF_8)

    private fun openShippedConfig(): InputStream? = javaClass.classLoader.getResourceAsStream("config.yml")

    private fun shippedConfig(): ByteArray = checkNotNull(openShippedConfig()) { "Missing config.yml" }.use { it.readBytes() }

    /** A clock that stays at [now] until a test moves it. */
    private class SteppedClock(@Volatile var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        const val CURRENT_CRATE = "config-version: 2\nname: Alpha\n"
    }
}
