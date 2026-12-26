package so.alaz.slate.crate

import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.toKotlinDuration
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.plugin.java.JavaPlugin
import org.jetbrains.annotations.VisibleForTesting
import so.alaz.slate.economy.MoneyAmounts
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.config.SlotRangeParser
import so.alaz.slate.config.ValidationResult
import so.alaz.slate.config.ValidationWarning
import so.alaz.slate.display.CrateDisplayConfig
import so.alaz.slate.display.CrateItemDisplayConfig
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.probability.SelectionDefinition
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.AtomicWriter
import so.alaz.taffy.config.ConfigLoadException
import so.alaz.taffy.config.ConfigProblem
import so.alaz.taffy.config.StrictYaml
import so.alaz.taffy.config.YamlFolder
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.platform.Durations

private const val CRATE_FILE_SUFFIX = ".yml"

/**
 * The crates of the crates folder. Each load converts the currency amounts of a crate file older than
 * [CrateFileUpgrades.MAJOR_UNITS_VERSION] as [amountUnits] says, and then lets [amountUnits] end the conversion through
 * [CrateAmountUnits.finishWhenDone].
 *
 * The crates in effect are replaced in one step, so a reader on any thread sees the crates before a reload or after
 * it, never a part of them. Each crate file that loads is kept as `backups/crates/last-good/<id>.yml` when its bytes
 * differ from that copy, and when a reload finds a crate file gone, the copy of its id is deleted unless a crate of
 * that id is still in effect. [copies] runs those writes and deletes, which block on file I/O, and must run them one
 * at a time in the order it is given them.
 */
class CrateManager(
    private val plugin: JavaPlugin,
    private val validator: ConfigValidator,
    private val amountUnits: CrateAmountUnits = CrateAmountUnits.none(),
    private val copies: Executor = Executor(Runnable::run),
    private val pluginConfigProvider: () -> PluginConfig,
) {
    private val inEffect = AtomicReference(InEffect.of(emptyMap()))
    private val lastKnownGoodByFile = ConcurrentHashMap<String, LoadedCrate>()
    private val itemProblems = ConcurrentHashMap<String, List<CrateItemProblem>>()

    fun byId(id: String): CrateDefinition? = inEffect.get().crates[id]

    /** The path of the file the crate [id] in effect was loaded from, as `File(cratesFolder, name).path` writes it. */
    fun filePath(id: String): String? = inEffect.get().paths[id]

    fun all(): Collection<CrateDefinition> = inEffect.get().crates.values

    /** The custom items of the crate [crateId] that were not built when its items were last checked. */
    @VisibleForTesting
    internal fun itemProblems(crateId: String): List<CrateItemProblem> = itemProblems[crateId].orEmpty()

    /** The crates folder, `crates` in the data folder. */
    fun cratesFolder(): File = File(plugin.dataFolder, CRATES_FOLDER)

    /** The copy [reload] keeps of the crate file of [crateId] once it has loaded, and serves at startup in its place. */
    fun lastGoodCopy(crateId: String): Path =
        plugin.dataFolder.toPath().resolve(LAST_GOOD_FOLDER).resolve(crateId + CRATE_FILE_SUFFIX)

    /**
     * Reads every crate file as [reload] does, at startup: a file that fails and has no crate loaded before is served
     * from its [lastGoodCopy] when that copy loads, as [ReloadFileStatus.RETAINED_LAST_GOOD] with
     * [ReloadFileOutcome.lastGoodCopy] naming the copy.
     */
    fun load(): ReloadSummary = reloadAll(fromCopies = true)

    /**
     * Reads every crate file of the crates folder through [CrateFileUpgrades.folder], which upgrades a file older than
     * [CrateFileUpgrades.CURRENT_VERSION] before it is parsed and refuses a newer one.
     *
     * A crate takes the id of its file name without the suffix, also in a subfolder, and every file of an id that more
     * than one file gives fails. A file that fails keeps the crate it last loaded. The outcomes are keyed by the path
     * of each file, as `File(cratesFolder, name).path` writes it. When the folder cannot be listed, the crates in
     * effect stay and the outcome of the folder is [ReloadFileStatus.FAILED].
     *
     * The custom items of every crate in effect are then checked through [CrateItemChecks]. An item that is not built
     * leaves its crate loaded, and menus show it as a placeholder. Each one is logged as a warning naming the file,
     * the setting, the item and the reason, and added to the warnings of its file in
     * [ReloadSummary.cratePerFileResults], except an item whose plugin is still loading its items: one line per such
     * plugin names the crates [recheckItems] checks once it has loaded them. The items whose plugin failed to build
     * them are given to [ItemFactory.failedAtLastCheck], so menus show their placeholder without building them again.
     * Each reward item whose `serialized` stack does not decode, as [CrateItemChecks.undecodable] finds it, also leaves
     * its crate loaded and is logged and added to the warnings of its file, naming the file, the setting and why.
     */
    fun reload(): ReloadSummary = reloadAll(fromCopies = false)

    @Synchronized
    private fun reloadAll(fromCopies: Boolean): ReloadSummary {
        val cratesDir = cratesFolder().apply { mkdirs() }
        val results = mutableMapOf<String, ValidationResult>()
        val parsed = sortedMapOf<String, LoadedCrate>()
        val recursive = pluginConfigProvider().crateScanRecursive
        val notes = mutableListOf<String>()
        val report = try {
            CrateFileUpgrades.folder(
                cratesDir.toPath(),
                plugin.logger,
                recursive,
                amountUnits.conversion(),
                notes::add,
                LogUtil::warn,
            )
                .loadReport { _, fileName, yaml ->
                    val file = File(cratesDir, fileName)
                    logNotes(file, notes)
                    val loaded = parseLoaded(file, file, crateIdOf(fileName), yaml, results)
                    parsed[fileName] = loaded
                    YamlFolder.Parsed(loaded.crate, emptyList())
                }
        } catch (failure: ConfigLoadException) {
            return folderUnreadable(cratesDir, failure.message.orEmpty())
        }
        amountUnits.finishWhenDone(recursive)

        val failures = sortedMapOf<String, String>()
        report.problems()
            .filter { it.severity() == ConfigProblem.Severity.ERROR }
            .forEach { problem ->
                val name = problem.file() ?: return@forEach
                failures.merge(name, failureMessage(name, problem.message())) { first, next -> "$first; $next" }
            }
        val fileNames = (parsed.keys + failures.keys).toSortedSet()
        val duplicates = mutableSetOf<String>()
        fileNames.filter { it.endsWith(CRATE_FILE_SUFFIX, ignoreCase = true) }
            .groupBy(::crateIdOf)
            .filterValues { it.size > 1 }
            .forEach { (id, names) ->
                val line = duplicateLine(id, names)
                names.forEach { name ->
                    parsed.remove(name)
                    duplicates += name
                    failures.merge(name, line) { own, duplicate -> "$own; $duplicate" }
                }
            }

        var filesUpdated = 0
        var filesRetained = 0
        var filesFailed = 0
        val fileOutcomes = mutableMapOf<String, ReloadFileOutcome>()
        val seenPaths = mutableSetOf<String>()
        val activeByFile = linkedMapOf<String, LoadedCrate>()
        val updated = mutableListOf<LoadedCrate>()

        for (fileName in fileNames) {
            val filePath = File(cratesDir, fileName).path
            seenPaths += filePath
            val loaded = parsed[fileName]
            if (loaded != null) {
                lastKnownGoodByFile[filePath] = loaded
                activeByFile[filePath] = loaded
                updated += loaded
                filesUpdated++
                fileOutcomes[filePath] = ReloadFileOutcome(status = ReloadFileStatus.UPDATED, crateId = loaded.crate.id)
                continue
            }
            val details = failures[fileName]
            val retained = lastKnownGoodByFile[filePath]
            val copy = if (retained == null && fromCopies && fileName !in duplicates) {
                fromLastGoodCopy(File(cratesDir, fileName), crateIdOf(fileName), notes)
            } else {
                null
            }
            when {
                retained != null -> {
                    activeByFile[filePath] = retained
                    filesRetained++
                    fileOutcomes[filePath] = ReloadFileOutcome(
                        status = ReloadFileStatus.RETAINED_LAST_GOOD,
                        crateId = retained.crate.id,
                        details = details,
                    )
                }
                copy != null -> {
                    lastKnownGoodByFile[filePath] = copy
                    activeByFile[filePath] = copy
                    filesRetained++
                    fileOutcomes[filePath] = ReloadFileOutcome(
                        status = ReloadFileStatus.RETAINED_LAST_GOOD,
                        crateId = copy.crate.id,
                        details = details,
                        lastGoodCopy = lastGoodCopyName(copy.crate.id),
                    )
                }
                else -> {
                    filesFailed++
                    fileOutcomes[filePath] = ReloadFileOutcome(status = ReloadFileStatus.FAILED, details = details)
                }
            }
        }

        val removedPaths = lastKnownGoodByFile.keys - seenPaths
        val removedIds = mutableSetOf<String>()
        for (removed in removedPaths) {
            lastKnownGoodByFile.remove(removed)?.let { removedIds += it.crate.id }
            fileOutcomes[removed] = ReloadFileOutcome(
                status = ReloadFileStatus.REMOVED,
            )
        }

        inEffect.set(InEffect.of(activeByFile))
        itemProblems.clear()
        checkItems(activeByFile.mapValues { it.value.crate }, results)
        keepLastGood(updated)
        removedIds.forEach(::forgetLastGood)
        fileOutcomes.forEach(::logOutcome)

        return ReloadSummary(
            filesTotal = fileNames.size,
            filesUpdated = filesUpdated,
            filesRetained = filesRetained,
            filesFailed = filesFailed,
            filesRemoved = removedPaths.size,
            cratesLoaded = inEffect.get().crates.size,
            cratesFailed = filesFailed,
            cratePerFileResults = results,
            fileOutcomes = fileOutcomes,
        )
    }

    /**
     * Reads the crate [files] of the crates folder, each through [YamlFolder.loadOne] as [reload] reads a file, for
     * [applyReads]. A file that does not exist is read as removed. The reads block on file I/O and change nothing in
     * effect, so call off the server threads. A file outside the crates folder, or one [YamlFolder.loadOne] does not
     * read, makes [applyReads] run a whole [reload].
     */
    fun readFiles(files: Collection<File>): FileReads {
        val cratesDir = cratesFolder()
        val folderPath = cratesDir.toPath().toAbsolutePath().normalize()
        val recursive = pluginConfigProvider().crateScanRecursive
        val notes = mutableListOf<String>()
        val folder = CrateFileUpgrades.folder(
            cratesDir.toPath(),
            plugin.logger,
            recursive,
            amountUnits.conversion(),
            notes::add,
            LogUtil::warn,
        )
        val reads = files.map { given ->
            val path = given.toPath().toAbsolutePath().normalize()
            if (!path.startsWith(folderPath) || path == folderPath) return@map FileRead.Unread(given.path)
            val fileName = folderPath.relativize(path).joinToString("/")
            val file = File(cratesDir, fileName)
            if (!file.isFile) return@map FileRead.Missing(file.path)
            if (!fileName.endsWith(CRATE_FILE_SUFFIX)) return@map FileRead.Unread(file.path)
            val results = mutableMapOf<String, ValidationResult>()
            val loaded = folder.loadOne(fileName.dropLast(CRATE_FILE_SUFFIX.length)) { _, name, yaml ->
                logNotes(File(cratesDir, name), notes)
                parseLoaded(File(cratesDir, name), File(cratesDir, name), crateIdOf(name), yaml, results)
            } ?: return@map FileRead.Unread(file.path)
            val crate = loaded.entries().values.firstOrNull()
            if (crate != null) {
                FileRead.Parsed(file.path, crate, results[file.path])
            } else {
                val details = loaded.errors().joinToString("; ") { failureMessage(fileName, it) }
                FileRead.Failed(file.path, details, results[file.path])
            }
        }
        return FileReads(reads)
    }

    /**
     * Puts the crates [reads] read in effect in place of those of the same files, in one step, as [reload] puts the
     * crates of every file: a file that failed keeps the crate it last loaded, a file that is gone takes its crate out
     * of effect, and a file whose crate id another file in effect gives fails. The custom items of each crate read are
     * then checked as [reload] checks them. A read [readFiles] could not make through [YamlFolder.loadOne], such as of
     * a file whose suffix is not `.yml` in lower case, is made by a whole [reload] instead.
     *
     * The outcomes are keyed by the path of each file, as `File(cratesFolder, name).path` writes it. Call on a thread
     * that may build items.
     */
    @Synchronized
    fun applyReads(reads: FileReads): ReloadSummary {
        if (reads.entries.any { it is FileRead.Unread }) return reload()
        val active = LinkedHashMap(inEffect.get().byPath)
        val results = mutableMapOf<String, ValidationResult>()
        val fileOutcomes = mutableMapOf<String, ReloadFileOutcome>()
        val checked = linkedMapOf<String, CrateDefinition>()
        val updated = mutableListOf<LoadedCrate>()
        var filesUpdated = 0
        var filesRetained = 0
        var filesFailed = 0
        var filesRemoved = 0
        val removedIds = mutableSetOf<String>()
        for (read in reads.entries) {
            read.result?.let { results[read.path] = it }
            val previous = active[read.path]?.crate?.id
            val failure = when (read) {
                is FileRead.Missing -> {
                    lastKnownGoodByFile.remove(read.path)
                    active.remove(read.path)
                    previous?.let(itemProblems::remove)
                    filesRemoved++
                    fileOutcomes[read.path] = ReloadFileOutcome(status = ReloadFileStatus.REMOVED)
                    val name = File(read.path).name
                    if (name.endsWith(CRATE_FILE_SUFFIX, ignoreCase = true)) removedIds += crateIdOf(name)
                    continue
                }
                is FileRead.Parsed -> {
                    val id = read.loaded.crate.id
                    val other = active.entries.firstOrNull { it.key != read.path && it.value.crate.id == id }?.key
                    if (other == null) {
                        lastKnownGoodByFile[read.path] = read.loaded
                        active[read.path] = read.loaded
                        checked[read.path] = read.loaded.crate
                        updated += read.loaded
                        filesUpdated++
                        fileOutcomes[read.path] = ReloadFileOutcome(status = ReloadFileStatus.UPDATED, crateId = id)
                        continue
                    }
                    duplicateLine(id, listOf(other, read.path).map { nameOf(it) }.sorted())
                }
                is FileRead.Failed -> read.details
                is FileRead.Unread -> continue
            }
            val retained = lastKnownGoodByFile[read.path]
            if (retained != null) {
                active[read.path] = retained
                filesRetained++
                fileOutcomes[read.path] = ReloadFileOutcome(
                    status = ReloadFileStatus.RETAINED_LAST_GOOD,
                    crateId = retained.crate.id,
                    details = failure,
                )
            } else {
                active.remove(read.path)
                previous?.let(itemProblems::remove)
                filesFailed++
                fileOutcomes[read.path] = ReloadFileOutcome(status = ReloadFileStatus.FAILED, details = failure)
            }
        }
        inEffect.set(InEffect.of(active))
        checkItems(checked, results)
        keepLastGood(updated)
        removedIds.forEach(::forgetLastGood)
        fileOutcomes.forEach(::logOutcome)
        return ReloadSummary(
            filesTotal = reads.entries.size,
            filesUpdated = filesUpdated,
            filesRetained = filesRetained,
            filesFailed = filesFailed,
            filesRemoved = filesRemoved,
            cratesLoaded = inEffect.get().crates.size,
            cratesFailed = filesFailed,
            cratePerFileResults = results,
            fileOutcomes = fileOutcomes,
        )
    }

    /**
     * An edit of the crate [crateId] in effect, which holds the bytes that crate was loaded from, or null when no
     * such crate is in effect. The edit is written against [baseRevision], the revision of the bytes it started from,
     * which is that of those bytes unless given: an editor that shows an earlier crate of the id passes the
     * [CrateDefinition.contentHash] of that crate. A setting those bytes hold under an old name is under its new name
     * in the edit, as [CrateFileUpgrades.readOldNames] moves it, so a save writes the new name.
     */
    fun edit(crateId: String, baseRevision: String? = null): CrateEdit? {
        val state = inEffect.get()
        val loaded = state.loadedById[crateId] ?: return null
        val file = File(state.paths[crateId] ?: return null)
        val yaml = try {
            StrictYaml.parse(String(loaded.bytes, StandardCharsets.UTF_8), file.name)
        } catch (_: ConfigLoadException) {
            return null
        }
        CrateFileUpgrades.readOldNames(yaml)
        return CrateEdit(loaded.crate, file, yaml, baseRevision ?: AtomicWriter.revision(loaded.bytes))
    }

    /**
     * Why [text] cannot be the crate file [file], or null when it loads as a crate: it must be YAML, hold
     * [CrateFileUpgrades.VERSION_KEY] as [CrateFileUpgrades.CURRENT_VERSION] and pass the checks a reload makes of the
     * file. Nothing is read from the disk or written.
     */
    fun problems(file: File, text: String): String? {
        val yaml = try {
            StrictYaml.parse(text, file.name)
        } catch (failure: ConfigLoadException) {
            return failure.message.orEmpty()
        }
        val version = yaml.get(CrateFileUpgrades.VERSION_KEY)
        if (CrateFileUpgrades.version(version) != CrateFileUpgrades.CURRENT_VERSION) {
            return "${CrateFileUpgrades.VERSION_KEY} is ${version ?: "missing"}; Slate writes crate files of version " +
                "${CrateFileUpgrades.CURRENT_VERSION}"
        }
        return try {
            parseFile(file, crateIdOf(file.name), yaml, mutableMapOf())
            null
        } catch (failure: ConfigLoadException) {
            failure.message.orEmpty()
        }
    }

    /**
     * Checks again the custom items of every crate in effect that names an item of [plugin], as [reload] checks them,
     * and gives the ids of those crates. An item that is not built is logged as a warning, as [reload] logs it, unless
     * the last check of its crate found it not built for the same reason. The items whose plugin failed to build them
     * are given to [ItemFactory.failedAtLastCheck] again.
     */
    fun recheckItems(plugin: CustomItemPlugin): Set<String> {
        val checked = sortedSetOf<String>()
        val state = inEffect.get()
        state.crates.values.filter { CrateItemChecks.usesPlugin(it, plugin) }.forEach { crate ->
            val previous = itemProblems[crate.id].orEmpty()
            val problems = CrateItemChecks.check(crate)
            if (problems.isEmpty()) itemProblems.remove(crate.id) else itemProblems[crate.id] = problems
            val path = state.paths[crate.id] ?: crate.id
            problems.filterNot { it.waiting || it in previous }
                .forEach { LogUtil.validationWarning(itemWarning(path, it)) }
            checked += crate.id
        }
        publishFailedItems()
        return checked
    }

    /**
     * Checks the custom items and the serialized reward items of the crates [checked], keyed by the path of their file,
     * and records their problems.
     */
    private fun checkItems(checked: Map<String, CrateDefinition>, results: MutableMap<String, ValidationResult>) {
        val waiting = sortedMapOf<String, MutableSet<String>>()
        checked.forEach { (path, crate) ->
            val undecodable = CrateItemChecks.undecodable(crate).map { ValidationWarning(path, it.setting, it.describe()) }
            val problems = CrateItemChecks.check(crate)
            if (problems.isEmpty()) itemProblems.remove(crate.id) else itemProblems[crate.id] = problems
            val warnings = undecodable + problems.filterNot { it.waiting }.map { itemWarning(path, it) }
            warnings.forEach(LogUtil::validationWarning)
            if (warnings.isNotEmpty()) {
                val result = results[path] ?: ValidationResult(emptyList(), emptyList())
                results[path] = result.copy(warnings = result.warnings + warnings)
            }
            problems.filter { it.waiting }
                .forEach { waiting.getOrPut(it.item.plugin.plugin()) { sortedSetOf() } += crate.id }
        }
        waiting.forEach { (plugin, crateIds) ->
            LogUtil.info(
                "$plugin is still loading its items; the items of the crates ${crateIds.joinToString(", ")} " +
                    "are checked once it has loaded them",
            )
        }
        publishFailedItems()
    }

    private fun publishFailedItems() {
        ItemFactory.failedAtLastCheck(
            itemProblems.values.flatten()
                .filter { it.reason == CustomItems.Built.Reason.FAILED }
                .mapTo(HashSet()) { it.item },
        )
    }

    private fun itemWarning(path: String, problem: CrateItemProblem): ValidationWarning =
        ValidationWarning(path, problem.setting, "${problem.describe()}; menus show a placeholder in its place")

    private fun logOutcome(path: String, outcome: ReloadFileOutcome) {
        when (outcome.status) {
            ReloadFileStatus.FAILED -> LogUtil.warn("Reload failed for $path :: ${outcome.details ?: "unknown error"}")
            ReloadFileStatus.RETAINED_LAST_GOOD -> if (outcome.lastGoodCopy != null) {
                LogUtil.warn(
                    "$path did not load, so crate ${outcome.crateId} is loaded from its last good copy " +
                        "${outcome.lastGoodCopy} :: ${outcome.details ?: "validation/parse failure"}",
                )
            } else {
                LogUtil.warn("Reload retained last-known-good for $path :: ${outcome.details ?: "validation/parse failure"}")
            }
            ReloadFileStatus.REMOVED -> LogUtil.info("Removed crate file from runtime: $path")
            ReloadFileStatus.UPDATED -> LogUtil.debug("Reload updated $path -> ${outcome.crateId}")
        }
    }

    private fun logNotes(file: File, notes: MutableList<String>) {
        notes.forEach { LogUtil.warn("${file.path}: $it") }
        notes.clear()
    }

    /** The message of a failure line of the file [name], without the file name and the step prefix before it. */
    private fun failureMessage(name: String, line: String): String =
        line.removePrefix("$name: ").removePrefix(CrateFileUpgrades.UNKNOWN_UNIT_PREFIX)

    private fun duplicateLine(id: String, names: List<String>): String =
        "the crate id $id comes from more than one file (${names.joinToString(", ")}); give each crate file its own name"

    /** The name of the crate file at [path] as the crates folder lists it, with `/` between the parts. */
    private fun nameOf(path: String): String {
        val folder = cratesFolder().toPath().toAbsolutePath().normalize()
        return folder.relativize(File(path).toPath().toAbsolutePath().normalize()).joinToString("/")
    }

    private fun lastGoodCopyName(crateId: String): String = "$LAST_GOOD_FOLDER/$crateId$CRATE_FILE_SUFFIX"

    /**
     * The crate of the [lastGoodCopy] of [crateId], checked as the crate file [file], or null when there is no copy or
     * it does not load, which is logged.
     */
    private fun fromLastGoodCopy(file: File, crateId: String, notes: MutableList<String>): LoadedCrate? {
        val folder = plugin.dataFolder.toPath().resolve(LAST_GOOD_FOLDER)
        if (!Files.isRegularFile(folder.resolve(crateId + CRATE_FILE_SUFFIX))) return null
        val loaded = CrateFileUpgrades.folder(folder, plugin.logger, false, amountUnits.conversion(), notes::add, LogUtil::warn)
            .loadOne(crateId) { _, name, yaml ->
                logNotes(folder.resolve(name).toFile(), notes)
                parseLoaded(file, folder.resolve(name).toFile(), crateId, yaml, mutableMapOf())
            } ?: return null
        loaded.errors().forEach { LogUtil.warn("The last good copy ${lastGoodCopyName(crateId)} does not load either: $it") }
        return loaded.entries().values.firstOrNull()
    }

    /**
     * Deletes the [lastGoodCopy] of [crateId] through [copies], after the copies asked for before, when no crate of
     * that id is in effect by then.
     */
    private fun forgetLastGood(crateId: String) {
        copies.execute {
            if (byId(crateId) != null) return@execute
            try {
                Files.deleteIfExists(lastGoodCopy(crateId))
            } catch (failure: IOException) {
                LogUtil.warn(
                    "Could not delete the last good copy ${lastGoodCopyName(crateId)} of crate $crateId: " +
                        (failure.message ?: failure.javaClass.simpleName),
                )
            }
        }
    }

    /** Writes each of [loaded] to its [lastGoodCopy] through [copies] when the copy holds other bytes. */
    private fun keepLastGood(loaded: List<LoadedCrate>) {
        if (loaded.isEmpty()) return
        val wanted = loaded.map { it.crate.id to it.bytes }
        copies.execute {
            wanted.forEach { (crateId, bytes) ->
                val copy = lastGoodCopy(crateId)
                try {
                    val existing = try {
                        Files.readAllBytes(copy)
                    } catch (_: NoSuchFileException) {
                        null
                    }
                    if (!bytes.contentEquals(existing)) AtomicWriter.write(copy, String(bytes, StandardCharsets.UTF_8))
                } catch (failure: IOException) {
                    LogUtil.warn(
                        "Could not keep the last good copy of crate $crateId as ${lastGoodCopyName(crateId)}: " +
                            (failure.message ?: failure.javaClass.simpleName),
                    )
                }
            }
        }
    }

    private fun folderUnreadable(cratesDir: File, reason: String): ReloadSummary {
        LogUtil.warn("Reload failed for ${cratesDir.path} :: $reason; the loaded crates stay in effect")
        return ReloadSummary(
            filesTotal = 0,
            filesUpdated = 0,
            filesRetained = 0,
            filesFailed = 1,
            filesRemoved = 0,
            cratesLoaded = inEffect.get().crates.size,
            cratesFailed = 1,
            cratePerFileResults = emptyMap(),
            fileOutcomes = mapOf(cratesDir.path to ReloadFileOutcome(status = ReloadFileStatus.FAILED, details = reason)),
        )
    }

    /** The bytes of [file]. Throws [ConfigLoadException] when the file cannot be read. */
    private fun bytesOf(file: File): ByteArray = try {
        Files.readAllBytes(file.toPath())
    } catch (failure: IOException) {
        throw ConfigLoadException("could not read the file to hash its content: ${failure.message ?: failure.javaClass.simpleName}")
    }

    /** The crate id of the file [fileName], its path from the crates folder: the last part without the suffix. */
    private fun crateIdOf(fileName: String): String =
        fileName.substringAfterLast('/').dropLast(CRATE_FILE_SUFFIX.length)

    /**
     * The crate [yaml] describes, checked as the crate file [file], with the bytes of [source] it was read from and
     * their [CrateContentHash]. Throws [ConfigLoadException] as [parseFile] does, and when [source] cannot be read.
     * Each setting [yaml] holds under an old name is logged as a warning that names the old and the new name.
     */
    private fun parseLoaded(
        file: File,
        source: File,
        id: String,
        yaml: YamlConfiguration,
        results: MutableMap<String, ValidationResult>,
    ): LoadedCrate {
        val crate = parseFile(file, id, yaml, results, LogUtil::validationWarning)
        val bytes = bytesOf(source)
        return LoadedCrate(crate.copy(contentHash = CrateContentHash.of(bytes)), bytes)
    }

    /**
     * Validates and parses one crate file. A setting [yaml] holds under an old name is read under its new name, as
     * [CrateFileUpgrades.readOldNames] moves it, and gives a warning that names both, which is passed to [oldNames]
     * and put first among the warnings of the file. A file that fails throws [ConfigLoadException] with the reasons
     * joined by `; `. A [RuntimeException] other than [CrateConfigException] and [InvalidItemReferenceException] from
     * the validator or the parser is also logged with its stack trace and reported under `reload`.
     */
    private fun parseFile(
        file: File,
        id: String,
        yaml: YamlConfiguration,
        results: MutableMap<String, ValidationResult>,
        oldNames: (ValidationWarning) -> Unit = {},
    ): CrateDefinition {
        return try {
            val renamed = CrateFileUpgrades.readOldNames(yaml).map { ValidationWarning(file.path, it.old, it.describe()) }
            renamed.forEach(oldNames)
            val validated = validator.validate(file, yaml)
            val result = validated.copy(warnings = renamed + validated.warnings)
            results[file.path] = result
            if (!result.isValid) {
                throw ConfigLoadException(result.errors.joinToString("; ") { it.message })
            }
            parseCrate(id, yaml)
        } catch (failure: CrateConfigException) {
            throw ConfigLoadException(failure.message.orEmpty())
        } catch (failure: InvalidItemReferenceException) {
            throw ConfigLoadException(failure.message.orEmpty())
        } catch (failure: RuntimeException) {
            LogUtil.error("reload", "Failed to load crate file ${file.path}", failure)
            throw ConfigLoadException(failure.message ?: failure.javaClass.simpleName)
        }
    }

    /** A crate and the bytes of the file it was loaded from. */
    internal class LoadedCrate(val crate: CrateDefinition, val bytes: ByteArray)

    /** The crates in effect: [byPath] keyed by the path of their file, with the lookups derived from it. */
    private class InEffect private constructor(val byPath: Map<String, LoadedCrate>) {
        val loadedById: Map<String, LoadedCrate> = byPath.values.associateBy { it.crate.id }
        val crates: Map<String, CrateDefinition> = loadedById.mapValues { it.value.crate }
        val paths: Map<String, String> = byPath.entries.associate { (path, loaded) -> loaded.crate.id to path }

        companion object {
            fun of(byPath: Map<String, LoadedCrate>): InEffect = InEffect(LinkedHashMap(byPath))
        }
    }

    /** The crate files [readFiles] read, for [applyReads]. */
    class FileReads internal constructor(internal val entries: List<FileRead>)

    /** What [readFiles] read of the crate file at [path]. */
    internal sealed interface FileRead {
        val path: String
        val result: ValidationResult?
            get() = null

        class Parsed(override val path: String, val loaded: LoadedCrate, override val result: ValidationResult?) : FileRead

        class Failed(override val path: String, val details: String, override val result: ValidationResult?) : FileRead

        class Missing(override val path: String) : FileRead

        class Unread(override val path: String) : FileRead
    }

    companion object {
        /** The crates folder in the data folder. */
        const val CRATES_FOLDER = "crates"

        /** The folder of the data folder that holds the earlier versions of the crate files Slate writes. */
        const val VERSIONS_FOLDER = "backups/crates"

        /** The folder of the data folder that holds the last copy of each crate file that loaded. */
        const val LAST_GOOD_FOLDER = "backups/crates/last-good"
    }

    private fun parseCrate(id: String, yaml: YamlConfiguration): CrateDefinition {
        val selection = SelectionDefinition(
            mode = SelectionMode.parse(yaml.getString("selection.mode")) ?: SelectionMode.WEIGHTED,
            structure = SelectionStructure.parse(yaml.getString("selection.structure")) ?: SelectionStructure.FLAT,
            allowEmpty = yaml.getBoolean("selection.allow-empty", false),
            emptyWeight = yaml.getInt("selection.empty-weight", 0),
        )
        val tiers = yaml.getConfigurationSection("tiers")
            ?.getKeys(false)
            ?.associateWith { tierId ->
                PrizeTier(
                    id = tierId,
                    displayName = yaml.getString("tiers.$tierId.name", tierId).orEmpty(),
                    weight = yaml.getInt("tiers.$tierId.weight", 1),
                )
            }
            .orEmpty()

        val prizeSection = yaml.getConfigurationSection("prizes")
            ?: throw CrateConfigException("Missing prizes section for $id")
        val prizes = prizeSection.getKeys(false).map { key ->
            val path = "prizes.$key"
            Prize(
                id = key,
                name = yaml.getString("$path.name", key).orEmpty(),
                tier = yaml.getString("$path.tier"),
                weight = yaml.getInt("$path.weight", 0),
                chance = (yaml.get("$path.chance") as? Number)?.toDouble(),
                broadcast = yaml.getBoolean("$path.broadcast", false),
                broadcastMessage = yaml.getString("$path.broadcast-message", "").orEmpty(),
                items = PrizeItems.parse(yaml.getList("$path.items")),
                commands = yaml.getStringList("$path.commands"),
                messages = yaml.getStringList("$path.messages"),
                grants = parsePrizeGrants(path, yaml.getMapList("$path.grants")),
            )
        }

        val cmdRaw = yaml.get("key.custom-model-data")
        val customModelData = when (cmdRaw) {
            is Number -> listOf(cmdRaw.toFloat())
            is List<*> -> cmdRaw.mapNotNull { (it as? Number)?.toFloat() }
            else -> emptyList()
        }

        val keyMaterial = Material.matchMaterial(yaml.getString("key.material", "TRIPWIRE_HOOK").orEmpty())
            ?: Material.TRIPWIRE_HOOK
        val keyProvider =
            KeyProvider.of(yaml.getString("key.provider"), yaml.getString("key.item-id")) ?: KeyProvider.Vanilla

        val crate = CrateDefinition(
            id = id,
            crateVersion = yaml.getInt(CrateFileUpgrades.VERSION_KEY, CrateFileUpgrades.CURRENT_VERSION),
            name = yaml.getString("name", id).orEmpty(),
            type = CrateType.Unknown,
            requiredKeys = yaml.getInt("required-keys", 1),
            maxPulls = yaml.getInt("max-pulls", -1),
            cooldown = Durations.parseOrNull(yaml.getString("cooldown", "0s"))?.toKotlinDuration() ?: Duration.ZERO,
            allowedWorlds = normalizeWorlds(yaml.getStringList("allowed-worlds").toSet()),
            lifecycle = parseLifecycle(yaml),
            requirements = parseRequirements(yaml),
            costs = parseCrateCosts(yaml.getMapList("costs")),
            animation = parseAnimationConfig(yaml),
            preview = parsePreviewConfig(yaml),
            interaction = parseInteractionConfig(yaml),
            pityConfig = yaml.getConfigurationSection("pity")?.let { pity ->
                PityConfig(
                    enabled = pity.getBoolean("enabled", false),
                    opensRequired = pity.getInt("opens-required", 0),
                    guaranteedTier = pity.getString("guaranteed-tier", "").orEmpty(),
                )
            },
            keyDefinition = KeyDefinition(
                name = yaml.getString("key.name", "<yellow>$id Key</yellow>").orEmpty(),
                lore = yaml.getStringList("key.lore"),
                material = keyMaterial,
                customModelData = customModelData,
                customItemId = yaml.getString("key.item-model"),
                provider = keyProvider,
                providerItemId = yaml.getString("key.item-id"),
                glowing = yaml.getBoolean("key.glowing", false),
            ),
            prizes = prizes,
            tiers = tiers,
            selection = selection,
            display = parseDisplayConfig(yaml),
        )
        return crate
    }

    private fun parseLifecycle(yaml: YamlConfiguration): CrateLifecycleConfig {
        val state = CrateState.parse(yaml.getString("state")) ?: CrateState.ACTIVE
        val seasonalWindows = yaml.getMapList("seasonal.windows").mapNotNull { raw ->
            val startsRaw = raw["starts"]?.toString() ?: return@mapNotNull null
            val endsRaw = raw["ends"]?.toString() ?: return@mapNotNull null
            val starts = runCatching { Instant.parse(startsRaw) }.getOrNull() ?: return@mapNotNull null
            val ends = runCatching { Instant.parse(endsRaw) }.getOrNull() ?: return@mapNotNull null
            if (!ends.isAfter(starts)) return@mapNotNull null
            SeasonalWindow(startsAt = starts, endsAt = ends)
        }
        return CrateLifecycleConfig(
            state = state,
            seasonalWindows = seasonalWindows,
        )
    }

    private fun parseRequirements(yaml: YamlConfiguration): CrateRequirements =
        CrateRequirements(
            permissions = CratePermissionRequirements(
                open = yaml.getStringList("requirements.permissions.open").map(String::trim).filter { it.isNotBlank() }.toSet(),
                preview = yaml.getStringList("requirements.permissions.preview").map(String::trim).filter { it.isNotBlank() }.toSet(),
                list = yaml.getStringList("requirements.permissions.list").map(String::trim).filter { it.isNotBlank() }.toSet(),
            ),
            regions = CrateRegionRequirements(
                allow = yaml.getStringList("requirements.regions.allow").map(String::trim).filter { it.isNotBlank() }.toSet(),
                deny = yaml.getStringList("requirements.regions.deny").map(String::trim).filter { it.isNotBlank() }.toSet(),
                requireWorldGuard = yaml.getBoolean("requirements.regions.require-worldguard", false),
            ),
        )

    private fun parseAnimationConfig(yaml: YamlConfiguration): CrateAnimationConfig? {
        if (!yaml.contains("animation")) return null
        return CrateAnimationConfig(
            enabled = yaml.getBoolean("animation.enabled", false),
            template = yaml.getString("animation.template", "csgo").orEmpty(),
            tickInterval = yaml.getInt("animation.tick-interval", 1).coerceAtLeast(1),
            durationTicks = yaml.getInt("animation.duration-ticks", 80).coerceAtLeast(1),
            spinSpeedMultiplier = yaml.getDouble("animation.spin-speed-multiplier", 1.0).coerceAtLeast(0.1),
            revealTailTicks = yaml.getInt("animation.reveal-tail-ticks", 5).coerceAtLeast(1),
            soundTick = yaml.getString("animation.sound-tick")?.takeIf { runCatching { Sound.valueOf(it) }.isSuccess },
            soundReveal = yaml.getString("animation.sound-reveal")?.takeIf { runCatching { Sound.valueOf(it) }.isSuccess },
            soundTickVolume = yaml.getDouble("animation.sound-tick-volume", 1.0).toFloat().coerceAtLeast(0f),
            soundTickPitch = yaml.getDouble("animation.sound-tick-pitch", 1.0).toFloat().coerceIn(CrateAnimationConfig.MIN_PITCH, CrateAnimationConfig.MAX_PITCH),
            soundTickPitchRise = yaml.getDouble("animation.sound-tick-pitch-rise", 0.0).toFloat()
                .coerceIn(CrateAnimationConfig.MIN_PITCH - CrateAnimationConfig.MAX_PITCH, CrateAnimationConfig.MAX_PITCH - CrateAnimationConfig.MIN_PITCH),
            soundRevealVolume = yaml.getDouble("animation.sound-reveal-volume", 1.0).toFloat().coerceAtLeast(0f),
            soundRevealPitch = yaml.getDouble("animation.sound-reveal-pitch", 1.0).toFloat().coerceIn(CrateAnimationConfig.MIN_PITCH, CrateAnimationConfig.MAX_PITCH),
            skipPermission = yaml.getString("animation.skip-permission", "slate.animation.skip").orEmpty(),
            decoyCount = yaml.getInt("animation.decoy-count", 20).coerceAtLeast(0),
        )
    }

    private fun parsePreviewConfig(yaml: YamlConfiguration): CratePreviewConfig? {
        if (!yaml.contains("preview")) return null
        val raw = yaml.getString("preview.content-slots")
        val parsedSlots = if (raw != null) SlotRangeParser.parse(raw) else yaml.getIntegerList("preview.content-slots")
        return CratePreviewConfig(
            enabled = yaml.getBoolean("preview.enabled", true),
            rows = yaml.getInt("preview.rows", 6),
            borderMaterial = yaml.getString("preview.border-material", "BLACK_STAINED_GLASS_PANE").orEmpty(),
            contentSlots = parsedSlots.ifEmpty { CratePreviewConfig().contentSlots },
            navPrevSlot = yaml.getInt("preview.nav-prev-slot", 48),
            navNextSlot = yaml.getInt("preview.nav-next-slot", 50),
            navCloseSlot = yaml.getInt("preview.nav-close-slot", 49),
            infoSlot = yaml.getInt("preview.info-slot", 4),
            showChances = yaml.getBoolean("preview.show-chances", true),
            showTiers = yaml.getBoolean("preview.show-tiers", true),
        )
    }

    private fun parseInteractionConfig(yaml: YamlConfiguration): CrateInteractionConfig {
        val legacyLeftClickPreview = yaml.getBoolean("left-click-preview", false)
        val leftClickRaw = yaml.getString("left-click")
            ?: yaml.getString("interaction.left-click")
        val leftClickAction = when {
            legacyLeftClickPreview -> CrateLeftClickAction.OPEN_PREVIEW
            else -> CrateLeftClickAction.parse(leftClickRaw) ?: CrateLeftClickAction.NONE
        }
        return CrateInteractionConfig(leftClickAction = leftClickAction)
    }

    private fun parseDisplayConfig(yaml: YamlConfiguration): CrateDisplayConfig {
        val itemMaterial = Material.matchMaterial(yaml.getString("display.item.material", "CHEST").orEmpty())
            ?: Material.CHEST
        return CrateDisplayConfig(
            enabled = yaml.getBoolean("display.enabled", false),
            crateName = yaml.getString("name")?.takeIf { it.isNotBlank() },
            viewRange = yaml.getDouble("display.view-range", 32.0).toFloat().coerceIn(1.0f, 128.0f),
            billboard = parseBillboard(yaml.getString("display.billboard")) ?: Display.Billboard.CENTER,
            item = CrateItemDisplayConfig(
                enabled = yaml.getBoolean("display.item.enabled", true),
                material = itemMaterial,
                heightOffset = yaml.getDouble("display.item.height-offset", 1.85),
                scale = yaml.getDouble("display.item.scale", 0.75).toFloat().coerceIn(0.05f, 8.0f),
                transform = parseItemTransform(yaml.getString("display.item.transform")) ?: ItemDisplay.ItemDisplayTransform.FIXED,
            ),
            lineSpacing = yaml.getDouble("display.line-spacing", 0.28).coerceIn(0.05, 2.0),
            lines = yaml.getStringList("display.lines"),
        )
    }

    private fun parseBillboard(raw: String?): Display.Billboard? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "fixed" -> Display.Billboard.FIXED
        "vertical" -> Display.Billboard.VERTICAL
        "horizontal" -> Display.Billboard.HORIZONTAL
        "center", "centre" -> Display.Billboard.CENTER
        else -> null
    }

    private fun parseItemTransform(raw: String?): ItemDisplay.ItemDisplayTransform? =
        ItemDisplay.ItemDisplayTransform.entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }

    private fun normalizeWorlds(input: Set<String>): Set<String> {
        if (input.isEmpty()) return emptySet()
        return input.flatMap { world ->
            val normalized = world.trim()
            if (normalized.isBlank()) return@flatMap emptySet<String>()
            val namespaced = if (":" in normalized) normalized else "minecraft:$normalized"
            when (normalized.lowercase()) {
                "world", "minecraft:world", "minecraft:overworld" -> setOf("world", "minecraft:world", "minecraft:overworld")
                "world_nether", "minecraft:world_nether", "minecraft:the_nether" -> setOf("world_nether", "minecraft:world_nether", "minecraft:the_nether")
                "world_the_end", "minecraft:world_the_end", "minecraft:the_end" -> setOf("world_the_end", "minecraft:world_the_end", "minecraft:the_end")
                else -> setOf(normalized, namespaced)
            }
        }.toSet()
    }

    private fun parseCrateCosts(raw: List<Map<*, *>>): List<CrateCost> =
        raw.mapIndexedNotNull { index, entry ->
            currencyEntry(entry, "costs[$index]") { amount, setting ->
                CrateCost.CurrencyCost(amount = amount, setting = setting)
            }
        }

    private fun parsePrizeGrants(prizePath: String, raw: List<Map<*, *>>): List<PrizeGrant> =
        raw.mapIndexedNotNull { index, entry ->
            currencyEntry(entry, "$prizePath.grants[$index]") { amount, setting ->
                PrizeGrant.CurrencyGrant(amount = amount, setting = setting)
            }
        }

    /**
     * Builds the cost or grant of a `type: currency` entry at [path], or gives null for an entry of another type or
     * one whose amount is not a number. [ConfigValidator] refuses a file with such an entry before it is parsed.
     */
    private fun <T> currencyEntry(
        entry: Map<*, *>,
        path: String,
        build: (amount: java.math.BigDecimal, setting: String) -> T,
    ): T? {
        if (entry["type"]?.toString()?.lowercase() != "currency") return null
        val amount = MoneyAmounts.parse(entry["amount"]) ?: return null
        return build(amount, "$path.amount")
    }
}
