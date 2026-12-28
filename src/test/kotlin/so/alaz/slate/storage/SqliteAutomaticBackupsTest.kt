package so.alaz.slate.storage

import io.mockk.every
import io.mockk.mockk
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.logging.Logger
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlinx.coroutines.test.runTest
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateAmountUnits
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.storage.AutomaticBackups.VersionStep
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.storage.StorageSettings

/**
 * The copies [AutomaticBackups] takes on SQLite before a start upgrades a server of Slate 0.6.0 or the config of a
 * current one, and before an import, put back through `/slate restore` and by putting the copied files back.
 */
@Tag("database")
class SqliteAutomaticBackupsTest {
    @TempDir
    lateinit var dataPath: Path

    private val clock = SteppedClock(Instant.parse("2026-12-25T12:00:00Z"))

    private val backups: Path get() = dataPath.resolve("backups")

    private val crates: Path get() = dataPath.resolve("crates")

    private val automatic: AutomaticBackups by lazy { AutomaticBackups(dataPath, clock) }

    @Test
    fun `upgrading a 0_6_0 server leaves dated copies that put the database, config yml and crate files back as they were`() =
        runTest {
            Files.copy(snapshot("config.yml"), dataPath.resolve("config.yml"))
            Files.createDirectories(crates)
            CRATES_060.forEach { Files.copy(snapshot("crates/$it"), crates.resolve(it)) }
            Files.copy(snapshot(SQLITE_FILE), dataPath.resolve(SQLITE_FILE))

            val upgrade = checkNotNull(automatic.beforeConfigUpgrade(::openShippedConfig))

            assertEquals(VersionStep(1, 6), upgrade.config)
            assertEquals(CRATES_060, upgrade.crateFiles)
            val folder = backups.resolve("before-config-20261225-120000")
            assertEquals(folder, upgrade.copy)

            val units = CrateAmountUnits.start(dataPath)
            val config = ConfigManager(slatePlugin())
            assertTrue(config.load().isValid)
            val copies = config.startup.backups.automaticCopies
            val before = automatic.layoutCopies()
            val settings = config.startup.database.toStorageSettings(copies)
            assertEquals(StorageSettings.sqlite(SQLITE_FILE).backupKeep(5), settings)
            val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), settings)
            storage.initialize()
            try {
                val layoutCopy = checkNotNull(automatic.layoutCopySince(before))
                assertTrue(layoutCopy.name.matches(Regex("""data-0\.7\.0-test-\d{8}-\d{6}\.db"""))) { layoutCopy.name }

                val lines = automatic.afterStart(storage, upgrade, layoutCopy)

                assertEquals(
                    listOf(
                        "The database as it was before this start upgraded its layout is $layoutCopy. To go back to it, " +
                            "run /slate restore ${layoutCopy.name}",
                    ),
                    lines,
                )
                assertEquals(listOf(layoutCopy.name), BackupFiles.names(backups))

                CrateManager(slatePlugin(), ConfigValidator(), units) { config.current }.load()
                CRATES_060.forEach { crate ->
                    assertEquals(CrateFileUpgrades.CURRENT_VERSION, yaml(crates.resolve(crate)).getInt("config-version"))
                }
                storage.setVirtualKeys(Snapshot060.ALEX, "legendary", 1)
                storage.upsertCrateAnchor("legendary", "minecraft:overworld", 99, 64, 99)

                val chosen = BackupFiles.choose(backups, layoutCopy.name) as BackupFiles.Choice.Accepted
                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))

                Snapshot060.VIRTUAL_KEYS.forEach { (key, amount) ->
                    assertEquals(amount, storage.getVirtualKeys(key.first, key.second), key.toString())
                }
                assertEquals(Snapshot060.ANCHORS, storage.listCrateAnchors())
            } finally {
                storage.shutdown()
            }

            putBack(folder)
            assertArrayEquals(snapshot("config.yml").use { it.readBytes() }, Files.readAllBytes(dataPath.resolve("config.yml")))
            CRATES_060.forEach { crate ->
                assertArrayEquals(snapshot("crates/$crate").use { it.readBytes() }, Files.readAllBytes(crates.resolve(crate)), crate)
            }
            assertFalse(Files.exists(folder.resolve("crates").resolve(CrateAmountUnits.FILE_NAME)))
        }

    @Test
    fun `a config upgrade of a database of the current layout copies it before-config, and that copy restores it`() =
        runTest {
            withStorage { it.setVirtualKeys(ALEX, "alpha", 9) }
            Files.writeString(
                dataPath.resolve("config.yml"),
                String(shippedConfig(), Charsets.UTF_8).replace("config-version: 6", "config-version: 5"),
            )
            val upgrade = checkNotNull(automatic.beforeConfigUpgrade(::openShippedConfig))
            assertEquals(VersionStep(5, 6), upgrade.config)

            val before = automatic.layoutCopies()
            withStorage { storage ->
                assertNull(automatic.layoutCopySince(before))

                val lines = automatic.afterStart(storage, upgrade, null)

                val copy = BackupFiles.names(backups).single()
                assertTrue(copy.matches(Regex("""manual-before-config-\d{8}-\d{6}\.db"""))) { copy }
                assertEquals(
                    listOf(
                        "The database as it was before the config upgrade of this start is ${backups.resolve(copy)}. " +
                            "To go back to it, run /slate restore $copy",
                    ),
                    lines,
                )
                storage.setVirtualKeys(ALEX, "alpha", 2)

                val chosen = BackupFiles.choose(backups, copy) as BackupFiles.Choice.Accepted
                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))

                assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
            }
        }

    @Test
    fun `a reload that upgrades a crate file leaves dated copies that put the database and the crate files back`() =
        runTest {
            Files.write(dataPath.resolve("config.yml"), shippedConfig())
            Files.createDirectories(crates)
            Files.writeString(crates.resolve("alpha.yml"), ALPHA)
            withStorage { storage ->
                storage.setVirtualKeys(ALEX, "alpha", 9)
                assertNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))
                assertFalse(Files.exists(backups))

                Files.writeString(crates.resolve("beta.yml"), OLD_BETA)
                val upgrade = checkNotNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))

                val folder = backups.resolve("before-config-20261225-120000")
                assertEquals(listOf("beta.yml"), upgrade.crateFiles)
                assertEquals(folder, upgrade.copy)
                val copy = BackupFiles.names(backups).single()
                assertEquals("manual-before-config-20261225-120000.db", copy)

                storage.setVirtualKeys(ALEX, "alpha", 2)
                Files.writeString(crates.resolve("beta.yml"), "config-version: 2\nname: Beta\n")

                val chosen = BackupFiles.choose(backups, copy) as BackupFiles.Choice.Accepted
                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))
                assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
                putBack(folder)
                assertEquals(OLD_BETA, Files.readString(crates.resolve("beta.yml")))
                assertEquals(ALPHA, Files.readString(crates.resolve("alpha.yml")))
            }
        }

    @Test
    fun `a reload whose config yml is not valid yaml still copies the database and the crates folder before it upgrades a crate file`() =
        runTest {
            val broken = "config-version: 6\nmax-bulk-open-amount: [\n"
            Files.writeString(dataPath.resolve("config.yml"), broken)
            Files.createDirectories(crates)
            Files.writeString(crates.resolve("alpha.yml"), ALPHA)
            Files.writeString(crates.resolve("beta.yml"), OLD_BETA)
            withStorage { storage ->
                storage.setVirtualKeys(ALEX, "alpha", 9)

                val upgrade = checkNotNull(automatic.beforeReload(storage, ::openShippedConfig, PluginConfig()))

                val folder = backups.resolve("before-config-20261225-120000")
                assertNull(upgrade.config)
                assertEquals(listOf("beta.yml"), upgrade.crateFiles)
                assertEquals(folder, upgrade.copy)
                assertEquals(broken, Files.readString(folder.resolve("config.yml")))
                assertEquals(OLD_BETA, Files.readString(folder.resolve("crates/beta.yml")))
                val copy = BackupFiles.names(backups).single()
                assertEquals("manual-before-config-20261225-120000.db", copy)

                storage.setVirtualKeys(ALEX, "alpha", 2)
                val chosen = BackupFiles.choose(backups, copy) as BackupFiles.Choice.Accepted
                assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))
                assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
            }
        }

    @Test
    fun `an import leaves dated copies that put the database and the crate files back as they were before it`() = runTest {
        Files.write(dataPath.resolve("config.yml"), shippedConfig())
        Files.createDirectories(crates)
        Files.writeString(crates.resolve("alpha.yml"), ALPHA)
        withStorage { storage ->
            storage.setVirtualKeys(ALEX, "alpha", 9)

            val copies = automatic.beforeImport(storage, keep = 2)

            val database = backups.resolve("manual-before-import-20261225-120000.db")
            val folder = backups.resolve("before-import-20261225-120000")
            assertEquals(database, copies.database)
            assertEquals(folder, copies.folder)
            assertEquals(
                listOf(
                    "The database as it was before this import is $database. To go back to it, run " +
                        "/slate restore manual-before-import-20261225-120000.db",
                    "config.yml and the crates folder as they were before this import are in $folder. To go back to " +
                        "them, put its files back in $dataPath.",
                ),
                copies.lines,
            )

            storage.setVirtualKeys(ALEX, "alpha", 50)
            storage.setVirtualKeys(BLAKE, "beta", 4)
            Files.writeString(crates.resolve("alpha.yml"), "config-version: 2\nname: Imported\n")
            Files.writeString(crates.resolve("beta.yml"), "config-version: 2\nname: Beta\n")

            val chosen = BackupFiles.choose(backups, database.name) as BackupFiles.Choice.Accepted
            assertInstanceOf(RestoreResult.Restored::class.java, AdminActions.restore(storage, chosen.file, null, null))
            assertEquals(9, storage.getVirtualKeys(ALEX, "alpha"))
            assertEquals(0, storage.getVirtualKeys(BLAKE, "beta"))
            putBack(folder)
            assertEquals(ALPHA, Files.readString(crates.resolve("alpha.yml")))
        }
    }

    @Test
    fun `imports keep the newest copies of the database and of the crates folder to the number they are given`() = runTest {
        Files.createDirectories(crates)
        Files.writeString(crates.resolve("alpha.yml"), ALPHA)
        withStorage { storage ->
            repeat(3) {
                clock.now = clock.now.plusSeconds(3600)
                automatic.beforeImport(storage, keep = 2)
            }

            assertEquals(
                listOf(
                    "before-import-20261225-140000",
                    "before-import-20261225-150000",
                    "manual-before-import-20261225-140000.db",
                    "manual-before-import-20261225-150000.db",
                ),
                backups.listDirectoryEntries().map { it.name }.sorted(),
            )
        }
    }

    /** Puts each file of the copy [folder] back in the data folder, over the file of its name. */
    private fun putBack(folder: Path) {
        Files.walk(folder).use { paths ->
            paths.filter { Files.isRegularFile(it) }.toList().forEach { file ->
                val target = dataPath.resolve(folder.relativize(file).toString())
                Files.createDirectories(target.parent)
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }

    private suspend fun withStorage(block: suspend (TaffyStorage) -> Unit) {
        val storage = TaffyStorage(storagePlugin(dataPath), ErrorReports(), StorageSettings.sqlite(SQLITE_FILE), clock)
        try {
            storage.initialize()
            block(storage)
        } finally {
            storage.shutdown()
        }
    }

    private fun slatePlugin(): SlatePlugin {
        val folder = dataPath.toFile()
        return mockk {
            every { dataFolder } returns folder
            every { logger } returns Logger.getAnonymousLogger()
            every { getResource("config.yml") } answers { openShippedConfig() }
        }
    }

    private fun snapshot(name: String): InputStream = Snapshot060.open(name)

    private fun yaml(file: Path): YamlConfiguration = YamlConfiguration().apply { loadFromString(Files.readString(file)) }

    private fun openShippedConfig(): InputStream? = javaClass.classLoader.getResourceAsStream("config.yml")

    private fun shippedConfig(): ByteArray = checkNotNull(openShippedConfig()) { "Missing config.yml" }.use { it.readBytes() }

    /** A clock that stays at [now] until a test moves it. */
    private class SteppedClock(@Volatile var now: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    private companion object {
        val ALEX: UUID = UUID.fromString("6f1c2b7e-3a4d-4e5f-8a9b-0c1d2e3f4a5b")
        val BLAKE: UUID = UUID.fromString("d2e3f4a5-b6c7-4d8e-9f01-23456789abcd")

        const val ALPHA = "config-version: 2\nname: Alpha\n"

        const val OLD_BETA = "config-version: 1\nname: Beta\n"

        /** The crate files of the 0.6.0 snapshot, in sorted order. */
        val CRATES_060 = listOf(
            "deepsea_slots.yml",
            "gilded_jackpot.yml",
            "inferno_cache.yml",
            "nebula_vault.yml",
            "relic_cache.yml",
            "shadow_contract.yml",
            "verdant_choice.yml",
        )
    }
}
