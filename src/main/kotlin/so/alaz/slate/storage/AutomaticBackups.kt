package so.alaz.slate.storage

import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.config.BackupsConfig
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.storage.Dialect

/**
 * The backups Slate takes on its own before it changes the data of the server, in the folder
 * [TaffyStorage.BACKUP_FOLDER] of [dataFolder], with the time of [clock] in UTC as `yyyyMMdd-HHmmss`:
 *
 * - Before Taffy's storage upgrades the layout of a SQLite database that holds tables, it copies the database to
 *   `data-<version>-<time>.db` and keeps the newest [so.alaz.taffy.storage.StorageSettings.backupKeep] of those
 *   copies. [layoutCopies] and [layoutCopySince] find the copy a start took.
 * - Before a start or a reload upgrades `config.yml` or a crate file, [beforeConfigUpgrade] copies `config.yml` and
 *   the crates folder to the folder `before-config-<time>`, and a SQLite database is copied to
 *   `manual-before-config-<time>.db` through [TaffyStorage.backup]: by [afterStart] once storage has started, unless
 *   the start took a layout copy, by [beforeReload] before a reload, and by [beforeFileReload] before crate files
 *   are read again on their own.
 * - Before an import, [beforeImport] copies a SQLite database to `manual-before-import-<time>.db` and `config.yml`
 *   and the crates folder to the folder `before-import-<time>`.
 *
 * A folder copy holds `config.yml` and the files of the folder `crates` as they were, either left out when it did not
 * exist. It is written under its name followed by `.tmp` and moved into place in one step, so a folder of the name is
 * always a complete copy. Copies under one label must not be taken at the same time; [beforeReload] and
 * [beforeFileReload] take the copies of one reload at a time.
 *
 * MySQL, MariaDB and PostgreSQL databases are not copied: the lines that [beforeStart] and [beforeImport] log tell
 * the owner to back them up with the database server's own tools.
 */
class AutomaticBackups(
    private val dataFolder: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val io: CoroutineContext = Dispatchers.IO,
) {
    /** The two `config-version` values of an upgrade of `config.yml`. */
    data class VersionStep(val from: Int, val to: Int)

    /** What upgrades `config.yml` and the crate files, by the name the log lines give it. */
    private enum class Occasion(val noun: String) {
        START("start"),
        RELOAD("reload"),
    }

    /**
     * What a start or a reload upgrades, from [beforeConfigUpgrade], [beforeReload] or [beforeFileReload].
     *
     * @property config the `config-version` of `config.yml` and the one it is upgraded to, or null when it is not
     *     upgraded
     * @property crateFiles the crate files that are upgraded, relative to the crates folder, with `/` between names
     * @property copy the folder that holds `config.yml` and the crates folder as they were, or null when they could
     *     not be copied
     * @property keep how many copies under the label [BEFORE_CONFIG] are kept, of the folder and of a SQLite
     *     database: `backups.automatic-copies` of `config.yml` as it was, or [BackupsConfig.DEFAULT_AUTOMATIC_COPIES]
     *     when it is not set. A value the settings refuse, one that is not a whole number from
     *     [BackupsConfig.MIN_AUTOMATIC_COPIES] to [BackupsConfig.MAX_AUTOMATIC_COPIES], counts as
     *     [BackupsConfig.DEFAULT_AUTOMATIC_COPIES] at a start and as that setting of the settings in effect at a
     *     reload, which keeps them. When a reload cannot read `config.yml` as YAML, and for [beforeFileReload], it is
     *     that setting of the settings in effect.
     */
    data class Upgrade(val config: VersionStep?, val crateFiles: List<String>, val copy: Path?, val keep: Int)

    /**
     * The copies [beforeImport] took.
     *
     * @property database the copy of a SQLite database, or null on MySQL, MariaDB and PostgreSQL
     * @property folder the folder that holds `config.yml` and the crates folder as they were
     * @property lines the lines for the import summary, which [beforeImport] also logs
     */
    data class ImportCopies(val database: Path?, val folder: Path, val lines: List<String>)

    private val backups: Path get() = dataFolder.resolve(TaffyStorage.BACKUP_FOLDER)

    /** Held by [beforeReload] and [beforeFileReload] while they take their copies. */
    private val reloads = Mutex()

    /**
     * Copies `config.yml` and the crates folder to the folder `before-config-<time>` when the start that runs now
     * upgrades `config.yml` or a crate file, keeps the newest [Upgrade.keep] of those folders, and logs what it
     * upgrades and where the copy is. When the newest of those folders already holds `config.yml` and the crate files
     * as they are, as after a start that stopped before it upgraded them, that folder is the copy and no other is
     * taken. Call before anything reads `config.yml` or the crate files, since it reads them as they are on disk. The
     * files are read and copied on the calling thread.
     *
     * `config.yml` is upgraded when its `config-version` is below that of the file [shipped] opens, the
     * `config.yml` inside the plugin jar. The crate files upgraded are those of [CrateFileUpgrades.upgradedFiles], in
     * subfolders too when `crate-scan-recursive` of `config.yml` is true. Nothing is upgraded when `config.yml`
     * exists and is not valid YAML, since the start then stops before it reads the crate files.
     *
     * A copy that fails is logged as a warning and gives [Upgrade.copy] null.
     *
     * @return what the start upgrades, or null when it upgrades nothing
     */
    fun beforeConfigUpgrade(shipped: () -> InputStream?): Upgrade? = beforeUpgrade(shipped, inEffect = null)

    /**
     * The work of [beforeConfigUpgrade] for a start, when [inEffect] is null, and for a reload, when [inEffect] is the
     * settings in effect, which the reload keeps when `config.yml` does not load. For a reload, subfolders of the
     * crates folder count when `crate-scan-recursive` is true on disk or in [inEffect], and a `config.yml` that is not
     * valid YAML is not upgraded while the crate files are counted as [inEffect] reads them.
     */
    private fun beforeUpgrade(shipped: () -> InputStream?, inEffect: PluginConfig?): Upgrade? {
        val occasion = if (inEffect == null) Occasion.START else Occasion.RELOAD
        val configFile = dataFolder.resolve(ConfigLoader.FILE_NAME)
        val exists = Files.exists(configFile)
        val owner = if (exists) readYaml(configFile) else null
        if (exists && owner == null) return inEffect?.let(::unloaded)
        val shippedVersion = shipped()?.use { readYaml(it.readAllBytes()) }?.get(ConfigLoader.VERSION_KEY) as? Int
        val config = owner?.let { CrateFileUpgrades.version(it.get(ConfigLoader.VERSION_KEY)) }
            ?.takeIf { shippedVersion != null && it < shippedVersion }
            ?.let { VersionStep(it, checkNotNull(shippedVersion)) }
        val onDisk = (owner?.get(SCAN_RECURSIVE) ?: owner?.get(OLD_SCAN_RECURSIVE)) as? Boolean ?: false
        val crateFiles = upgradedCrateFiles(onDisk || inEffect?.crateScanRecursive == true)
        return copyBefore(occasion, config, crateFiles, automaticCopies(owner, inEffect))
    }

    /** What a reload upgrades when `config.yml` is not valid YAML and the settings [inEffect] stay. */
    private fun unloaded(inEffect: PluginConfig): Upgrade? =
        copyBefore(Occasion.RELOAD, null, upgradedCrateFiles(inEffect.crateScanRecursive), keepOf(inEffect))

    /** The crate files of [CrateFileUpgrades.upgradedFiles], none when the crates folder cannot be read. */
    private fun upgradedCrateFiles(recursive: Boolean): List<String> = try {
        CrateFileUpgrades.upgradedFiles(dataFolder.resolve(CrateManager.CRATES_FOLDER), recursive)
    } catch (failure: IOException) {
        LogUtil.warn("Could not read the crates folder to check for crate files to upgrade: ${failure.message}")
        emptyList()
    }

    /**
     * Takes the folder copy of [beforeConfigUpgrade] under [BEFORE_CONFIG] when [config] or [crateFiles] names an
     * upgrade, keeping the newest [keep], and logs it.
     *
     * @return the upgrade, or null when [config] is null and [crateFiles] is empty
     */
    private fun copyBefore(occasion: Occasion, config: VersionStep?, crateFiles: List<String>, keep: Int): Upgrade? {
        if (config == null && crateFiles.isEmpty()) return null
        val upgraded = describe(config, crateFiles)
        val copy = try {
            unchangedCopy(BEFORE_CONFIG)?.also { prune(BEFORE_CONFIG, keep, it) } ?: copyFolder(BEFORE_CONFIG, keep)
        } catch (failure: IOException) {
            LogUtil.warn(
                "This ${occasion.noun} upgrades $upgraded, and ${ConfigLoader.FILE_NAME} and the crates folder could " +
                    "not be copied to $backups first: ${failure.message ?: failure.javaClass.simpleName}. Each " +
                    "upgraded file keeps its previous version beside it, with .v<N>.bak added to its name.",
            )
            return Upgrade(config, crateFiles, null, keep)
        }
        LogUtil.info("This ${occasion.noun} upgrades $upgraded. ${folderLine(copy, "they were")}")
        return Upgrade(config, crateFiles, copy, keep)
    }

    /**
     * The names of the `data-<version>-<time>.db` files in the backups folder, the copies Taffy's storage takes before
     * it upgrades the layout of a SQLite database, with the time each was last modified. Empty when the folder does
     * not exist or cannot be read.
     */
    fun layoutCopies(): Map<String, FileTime> = try {
        Files.list(backups).use { files ->
            files.filter { LAYOUT_COPY.matches(it.name) && it.isRegularFile() }
                .toList()
                .associate { it.name to it.getLastModifiedTime() }
        }
    } catch (unreadable: IOException) {
        emptyMap()
    }

    /** The newest file of [layoutCopies] that is not in [before] or was modified since, or null when there is none. */
    fun layoutCopySince(before: Map<String, FileTime>): Path? =
        layoutCopies().filter { (name, modified) -> before[name] != modified }
            .maxByOrNull { it.value }
            ?.let { backups.resolve(it.key) }

    /**
     * Call before [storage] starts, so the line is logged also when the start fails. On MySQL, MariaDB and PostgreSQL
     * it logs the line that tells the owner to back the database up with the database server's own tools, since
     * Slate takes no copy of it before the start upgrades its layout.
     *
     * @return the line it logged, or null on SQLite
     */
    fun beforeStart(storage: TaffyStorage): String? {
        if (storage.dialect == Dialect.SQLITE) return null
        return serverLine(storage).also(LogUtil::info)
    }

    /**
     * Call once storage has started, before any other database work. It logs the command that restores [layoutCopy],
     * the copy the start took before it upgraded the layout of a SQLite database. When [upgrade] is not null and
     * [layoutCopy] is null, it copies a SQLite database through [TaffyStorage.backup] under the label
     * [BEFORE_CONFIG], keeping the newest [Upgrade.keep] of those copies, and logs the command that restores it. A
     * failed copy is logged with its stack trace and reported.
     *
     * @return the lines it logged as information
     */
    suspend fun afterStart(storage: TaffyStorage, upgrade: Upgrade?, layoutCopy: Path?): List<String> {
        val lines = mutableListOf<String>()
        if (layoutCopy != null) lines += restoreLine("this start upgraded its layout", layoutCopy)
        if (upgrade != null && layoutCopy == null) databaseCopy(storage, Occasion.START, upgrade.keep)?.let(lines::add)
        lines.forEach(LogUtil::info)
        return lines
    }

    /**
     * Call before a reload reads `config.yml` or the crate files, with [inEffect], the settings in effect. When the
     * reload upgrades one of them, it takes the copy of [beforeConfigUpgrade] as a reload counts it, also when
     * `config.yml` is not valid YAML and the reload keeps [inEffect], and, on SQLite, copies the database through
     * [TaffyStorage.backup] under the label [BEFORE_CONFIG], keeping the newest [Upgrade.keep] of those copies, and
     * logs the command that restores it. Subfolders of the crates folder count when `crate-scan-recursive` is true on
     * disk or in [inEffect]. The file work runs on the context of this object, and the copies of one reload are taken
     * at a time. A failed database copy is logged with its stack trace and reported.
     *
     * @return what the reload upgrades, or null when it upgrades nothing
     */
    suspend fun beforeReload(storage: TaffyStorage, shipped: () -> InputStream?, inEffect: PluginConfig): Upgrade? =
        reloads.withLock {
            val upgrade = withContext(io) { beforeUpgrade(shipped, inEffect) } ?: return@withLock null
            databaseCopy(storage, Occasion.RELOAD, upgrade.keep)?.let(LogUtil::info)
            upgrade
        }

    /**
     * Call before the crate [files] are read again on their own, without `config.yml`, as the editor reads a file it
     * saves or reloads from disk. When one of them is a file of the crates folder that [CrateFileUpgrades.upgrades],
     * it takes the copies [beforeReload] takes, keeping the newest `backups.automatic-copies` of [inEffect]. The file
     * work runs on the context of this object, and the copies of one reload are taken at a time. A failed database
     * copy is logged with its stack trace and reported.
     *
     * @return what the reload upgrades, with [Upgrade.config] null, or null when it upgrades nothing
     */
    suspend fun beforeFileReload(storage: TaffyStorage, files: Collection<Path>, inEffect: PluginConfig): Upgrade? =
        reloads.withLock {
            val upgrade = withContext(io) {
                val crates = dataFolder.resolve(CrateManager.CRATES_FOLDER).toAbsolutePath().normalize()
                val crateFiles = files.map { it.toAbsolutePath().normalize() }
                    .filter { it.startsWith(crates) && it != crates && CrateFileUpgrades.upgrades(it) }
                    .map { crates.relativize(it).joinToString("/") }
                    .distinct()
                    .sorted()
                copyBefore(Occasion.RELOAD, null, crateFiles, keepOf(inEffect))
            } ?: return@withLock null
            databaseCopy(storage, Occasion.RELOAD, upgrade.keep)?.let(LogUtil::info)
            upgrade
        }

    /**
     * Copies a SQLite database through [TaffyStorage.backup] under the label [BEFORE_IMPORT], then `config.yml` and
     * the crates folder to the folder `before-import-<time>`, keeping the newest [keep] of each, and logs where they
     * are with the command that restores the database. On MySQL, MariaDB and PostgreSQL it copies only the folder and
     * logs the line that tells the owner to back the database up with the database server's own tools. The file work
     * runs on the context of this object.
     *
     * An import must not run when this throws.
     *
     * @return the copies, with the lines for the import summary
     * @throws IOException when `config.yml` or the crates folder cannot be copied
     * @throws IllegalArgumentException if [keep] is below 1
     * @throws Exception what [TaffyStorage.backup] throws when it cannot copy a SQLite database
     */
    suspend fun beforeImport(storage: TaffyStorage, keep: Int): ImportCopies {
        require(keep >= 1) { "keep is $keep; expected 1 or more" }
        val database = if (storage.dialect == Dialect.SQLITE) storage.backup(BEFORE_IMPORT, keep) else null
        val folder = withContext(io) { copyFolder(BEFORE_IMPORT, keep) }
        val lines = buildList {
            if (database != null) add(restoreLine("this import", database))
            add(folderLine(folder, "they were before this import"))
            if (database == null) add(serverLine(storage))
        }
        lines.forEach(LogUtil::info)
        return ImportCopies(database, folder, lines)
    }

    /**
     * Copies `config.yml` and the crates folder to the folder `<label>-<time>` of the backups folder, which replaces
     * a folder of that name, then keeps the newest [keep] folders of the label, the new one among them, as [prune]
     * does.
     *
     * @return the folder of the copy
     * @throws IOException when a file cannot be copied or the folder cannot be moved into place; the partial copy is
     *     removed
     */
    internal fun copyFolder(label: String, keep: Int): Path {
        val name = "$label-${STAMP.format(clock.instant())}"
        Files.createDirectories(backups)
        val target = backups.resolve(name)
        val partial = backups.resolve(name + PARTIAL)
        deleteTree(partial)
        try {
            Files.createDirectories(partial)
            if (Files.isDirectory(dataFolder.resolve(CrateManager.CRATES_FOLDER))) {
                Files.createDirectories(partial.resolve(CrateManager.CRATES_FOLDER))
            }
            for ((path, file) in sourceFiles()) {
                val copy = partial.resolve(path)
                Files.createDirectories(copy.parent)
                Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES)
            }
            deleteTree(target)
            Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: IOException) {
            try {
                deleteTree(partial)
            } catch (undeleted: IOException) {
                failure.addSuppressed(undeleted)
            }
            throw failure
        }
        prune(label, keep, target)
        return target
    }

    /**
     * Keeps [kept] and the newest [keep] minus one other folders `<label>-<time>` of the backups folder by the time
     * in their names, and deletes the others, with the folders `<label>-<time>.tmp` an interrupted copy left. A folder
     * that cannot be deleted is logged as a warning.
     */
    internal fun prune(label: String, keep: Int, kept: Path) {
        val copies = copyName(label)
        val folders = try {
            backupFolders()
        } catch (failure: IOException) {
            LogUtil.warn("Could not read $backups to remove old copies: ${failure.message}")
            return
        }
        val older = folders.filter { copies.matches(it.name) && it != kept }.sortedByDescending { it.name }
        val partials = folders.filter { it.name.endsWith(PARTIAL) && copies.matches(it.name.dropLast(PARTIAL.length)) }
        for (folder in older.drop((keep - 1).coerceAtLeast(0)) + partials) {
            try {
                deleteTree(folder)
            } catch (failure: IOException) {
                LogUtil.warn("Could not remove the old copy $folder: ${failure.message}")
            }
        }
    }

    /**
     * The newest folder `<label>-<time>` of the backups folder by the time in its name when it holds `config.yml` and
     * the files of the crates folder as they are now, byte for byte, and no other file; otherwise null.
     */
    private fun unchangedCopy(label: String): Path? = try {
        val copies = copyName(label)
        backupFolders().filter { copies.matches(it.name) }
            .maxByOrNull { it.name }
            ?.takeIf { newest ->
                val current = sourceFiles()
                val copied = treeFiles(newest)
                current.keys == copied.keys &&
                    current.all { (path, file) -> Files.mismatch(file, copied.getValue(path)) == -1L }
            }
    } catch (_: IOException) {
        null
    }

    /** The folders of the backups folder, links to folders left out; empty when it does not exist. */
    private fun backupFolders(): List<Path> = try {
        Files.list(backups).use { files -> files.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.toList() }
    } catch (_: NoSuchFileException) {
        emptyList()
    }

    /**
     * The files a folder copy holds, by their path in the copy with `/` between names, each with the file it copies:
     * `config.yml`, and the files of the crates folder under `crates`.
     */
    private fun sourceFiles(): Map<String, Path> = buildMap {
        val config = dataFolder.resolve(ConfigLoader.FILE_NAME)
        if (config.isRegularFile()) put(ConfigLoader.FILE_NAME, config)
        val crates = dataFolder.resolve(CrateManager.CRATES_FOLDER)
        if (Files.isDirectory(crates)) {
            treeFiles(crates).forEach { (path, file) -> put("${CrateManager.CRATES_FOLDER}/$path", file) }
        }
    }

    private suspend fun databaseCopy(storage: TaffyStorage, occasion: Occasion, keep: Int): String? {
        if (storage.dialect != Dialect.SQLITE) return null
        val copy = try {
            storage.backup(BEFORE_CONFIG, keep)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("storage", "Could not copy the SQLite database before the config upgrade", failure)
            return null
        }
        return restoreLine("the config upgrade of this ${occasion.noun}", copy)
    }

    private fun describe(config: VersionStep?, crateFiles: List<String>): String {
        val parts = buildList {
            if (config != null) {
                add("${ConfigLoader.FILE_NAME} from ${ConfigLoader.VERSION_KEY} ${config.from} to ${config.to}")
            }
            if (crateFiles.isNotEmpty()) {
                add(if (crateFiles.size == 1) "1 crate file" else "${crateFiles.size} crate files")
            }
        }
        return parts.joinToString(" and ")
    }

    private fun folderLine(folder: Path, asThey: String): String =
        "${ConfigLoader.FILE_NAME} and the crates folder as $asThey are in $folder. To go back to them, put its " +
            "files back in $dataFolder."

    private fun restoreLine(before: String, copy: Path): String =
        "The database as it was before $before is ${backups.resolve(copy.name)}. To go back to it, run " +
            "$RESTORE_COMMAND ${copy.name}"

    private fun serverLine(storage: TaffyStorage): String =
        "Slate keeps its data on a ${storage.databaseName} server and takes no copy of it before an upgrade or an " +
            "import: back it up first with the database server's own tools, such as ${dumpTool(storage.dialect)}."

    private fun readYaml(file: Path): YamlConfiguration? = try {
        readYaml(Files.readAllBytes(file))
    } catch (_: IOException) {
        null
    }

    private fun readYaml(bytes: ByteArray): YamlConfiguration? {
        val yaml = YamlConfiguration()
        return try {
            yaml.loadFromString(String(bytes, StandardCharsets.UTF_8))
            yaml
        } catch (_: InvalidConfigurationException) {
            null
        }
    }

    companion object {
        /** The label of the copies taken before a start or a reload upgrades `config.yml` or a crate file. */
        const val BEFORE_CONFIG = "before-config"

        /** The label of the copies taken before an import. */
        const val BEFORE_IMPORT = "before-import"

        /** The command that restores a SQLite database from a file of the backups folder. */
        const val RESTORE_COMMAND = "/slate restore"

        private const val SCAN_RECURSIVE = "crate-scan-recursive"
        private const val OLD_SCAN_RECURSIVE = "crateScanRecursive"
        private const val AUTOMATIC_COPIES = "backups.automatic-copies"
        private const val PARTIAL = ".tmp"

        /** The name of a copy Taffy's storage takes before it upgrades the layout of a SQLite database. */
        private val LAYOUT_COPY = Regex("""data-[A-Za-z0-9._-]+-\d{8}-\d{6}\.db""")

        private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)

        /** The name of a folder copy under [label]. */
        private fun copyName(label: String): Regex = Regex(Regex.escape(label) + """-\d{8}-\d{6}""")

        /**
         * The value [Upgrade.keep] describes, from the `config.yml` [owner] of the server, null when there is none,
         * and the settings [inEffect] of a reload, null at a start.
         */
        private fun automaticCopies(owner: YamlConfiguration?, inEffect: PluginConfig?): Int {
            val raw = owner?.get(AUTOMATIC_COPIES) ?: return BackupsConfig.DEFAULT_AUTOMATIC_COPIES
            if (raw is Int && raw in BackupsConfig.MIN_AUTOMATIC_COPIES..BackupsConfig.MAX_AUTOMATIC_COPIES) return raw
            return inEffect?.let(::keepOf) ?: BackupsConfig.DEFAULT_AUTOMATIC_COPIES
        }

        /** `backups.automatic-copies` of [settings], brought into its range. */
        private fun keepOf(settings: PluginConfig): Int =
            settings.backups.automaticCopies.coerceIn(BackupsConfig.MIN_AUTOMATIC_COPIES, BackupsConfig.MAX_AUTOMATIC_COPIES)

        /** The tool of the database server that writes a backup of a database of [dialect]. */
        private fun dumpTool(dialect: Dialect): String = when (dialect) {
            Dialect.MYSQL -> "mysqldump"
            Dialect.MARIADB -> "mariadb-dump"
            Dialect.POSTGRES -> "pg_dump"
            Dialect.SQLITE -> "sqlite3"
        }

        /**
         * The files in the folder [source], or the folder it leads to when it is a link, and in its subfolders, by
         * their path relative to it with `/` between names. A link inside it to a file counts as the file it leads
         * to, and a link inside it to a folder is left out.
         */
        private fun treeFiles(source: Path): Map<String, Path> {
            val root = source.toRealPath()
            val files = mutableMapOf<String, Path>()
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (Files.isRegularFile(file)) files[root.relativize(file).joinToString("/")] = file
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            return files
        }

        /** Deletes [root] with everything in it, links themselves and not what they lead to. Nothing when it is gone. */
        private fun deleteTree(root: Path) {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        Files.delete(file)
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                        if (exc != null) throw exc
                        Files.delete(dir)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
    }
}
