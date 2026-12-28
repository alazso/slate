package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import java.io.File
import java.nio.file.Files
import java.time.Instant
import kotlinx.coroutines.launch
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.admin.CrateAdminOperations
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEdit
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateState
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.ReloadFileStatus
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.message.MessageKeys

internal object ProbabilityCommandSupport {
    private const val CRATE_FILE_SUFFIX = ".yml"

    /** The most characters a new crate id may have. */
    const val MAX_CRATE_ID_LENGTH = 64

    private val CRATE_ID = Regex("[A-Za-z0-9][A-Za-z0-9_.+-]{0,${MAX_CRATE_ID_LENGTH - 1}}")

    data class MutabilityDecision(
        val allowed: Boolean,
        val warning: String? = null,
    )

    /**
     * The crate file of [crateId] in the crates folder: a file whose name without the suffix is [crateId] in the same
     * letter case, or else one whose name matches it in any letter case. The files and subfolders the crate loader
     * reads are searched: a name that starts with a dot is skipped, and with `crate-scan-recursive` a subfolder
     * reached through a symbolic link is not entered.
     */
    fun findCrateFile(crateId: String): File? {
        val files = crateFiles().toList()
        return files.firstOrNull { it.nameWithoutExtension == crateId }
            ?: files.firstOrNull { it.nameWithoutExtension.equals(crateId, ignoreCase = true) }
    }

    /**
     * Whether a crate file of the crate id [crateId], its file name without the suffix equal to [crateId] in the same
     * letter case, is in the files and subfolders of the crates folder that [findCrateFile] searches.
     */
    fun hasCrateFileOf(crateId: String): Boolean = crateFiles().any { it.nameWithoutExtension == crateId }

    /** The crate files [findCrateFile] searches, or none when Slate is not enabled or the crates folder is missing. */
    private fun crateFiles(): Sequence<File> {
        val plugin = SlateAPI.plugin() ?: return emptySequence()
        val recursive = SlateAPI.configManager()?.current?.crateScanRecursive == true
        val cratesDir = File(plugin.dataFolder, "crates")
        if (!cratesDir.exists()) return emptySequence()
        return if (recursive) {
            cratesDir.walkTopDown()
                .onEnter { it == cratesDir || (!it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath())) }
                .filter { it.isFile && isCrateFileName(it.name) }
        } else {
            cratesDir.listFiles { file -> file.isFile && isCrateFileName(file.name) }?.asSequence().orEmpty()
        }
    }

    /**
     * Whether a new crate file may take the id [crateId]. The id must be 1 to [MAX_CRATE_ID_LENGTH] of the characters
     * Brigadier's `word()` argument accepts (ASCII letters, digits, `_`, `-`, `.` and `+`), so it holds no path
     * separator, and must start with a letter or a digit, so it does not start with a dot, as the crate loader and
     * [findCrateFile] skip a file whose name starts with one. When [cratesDir] is given, the crate file of [crateId] in
     * [folder], [cratesDir] itself by default, must also sit inside [cratesDir] once both paths are made absolute and
     * normalized.
     */
    fun isAllowedCrateId(crateId: String, cratesDir: File? = null, folder: File? = cratesDir): Boolean {
        if (!CRATE_ID.matches(crateId)) return false
        if (cratesDir == null) return true
        val root = cratesDir.toPath().toAbsolutePath().normalize()
        val file = File(folder ?: cratesDir, crateId + CRATE_FILE_SUFFIX).toPath().toAbsolutePath().normalize()
        return file.startsWith(root)
    }

    /**
     * Tells [sender] how many anchors the delete that gave [deleted] removed with their holograms, when it removed any,
     * and which anchors of the crate it kept because their world is not loaded on this server, when it kept any.
     */
    fun reportDeletedAnchors(sender: CommandSender, deleted: CrateAdminOperations.Result.Ok) {
        if (deleted.anchorsRemoved > 0) {
            CommandMessages.chat(sender, MessageKeys.CRATE_DELETED_ANCHORS, mapOf("count" to deleted.anchorsRemoved))
        }
        val kept = deleted.anchorsInUnloadedWorlds
        if (kept.isEmpty()) return
        CommandMessages.chat(
            sender,
            MessageKeys.CRATE_DELETED_ANCHORS_UNLOADED_WORLDS,
            mapOf("count" to kept.size, "worlds" to kept.map { it.worldKey }.distinct().sorted().joinToString(", ")),
        )
    }

    /**
     * Tells [sender] that the crate file of [crateId] was deleted and the anchors of its crate could not be removed,
     * for [cause].
     */
    fun reportAnchorsKept(sender: CommandSender, crateId: String, cause: Throwable) {
        CommandMessages.chat(
            sender,
            MessageKeys.CRATE_DELETED_ANCHORS_KEPT,
            mapOf("crate" to crateId, "reason" to (cause.message ?: cause.javaClass.simpleName)),
        )
    }

    /** Tells [sender] that [crateId] can't be a crate id, and which ids can, as [isAllowedCrateId] decides. */
    fun refuseCrateId(sender: CommandSender, crateId: String) {
        CommandMessages.chat(
            sender,
            MessageKeys.CRATE_INVALID_ID,
            mapOf("crate" to crateId, "max" to MAX_CRATE_ID_LENGTH),
        )
    }

    private fun isCrateFileName(name: String): Boolean =
        !name.startsWith(".") && name.length > CRATE_FILE_SUFFIX.length &&
            name.endsWith(CRATE_FILE_SUFFIX, ignoreCase = true)

    /**
     * The crate file of [crateId], as [findCrateFile] finds it, parsed from the disk, with each setting it holds under
     * an old name moved to its new name as [CrateFileUpgrades.readOldNames] moves it, or null when there is none.
     */
    fun loadCrateFile(crateId: String): Pair<File, YamlConfiguration>? {
        val file = findCrateFile(crateId) ?: return null
        val yaml = YamlConfiguration.loadConfiguration(file)
        CrateFileUpgrades.readOldNames(yaml)
        return file to yaml
    }

    /**
     * An edit of the crate [crateId] in effect, from the bytes it was loaded from, as [so.alaz.slate.crate.CrateManager.edit]
     * gives it, or null when Slate is not enabled or no such crate is in effect.
     */
    fun edit(crateId: String): CrateEdit? = SlateAPI.crateManager()?.edit(crateId)

    /**
     * Runs [write] with the crate writer on the plugin scope, then runs [saved] when the write put its file in effect,
     * or, for a write that [deletes] the file, took it out of effect. Any other outcome is told to [sender] through
     * [reportWrite]. Returns [Command.SINGLE_SUCCESS] once the write is started, or 0 with a message to [sender] when
     * Slate is not enabled.
     */
    fun write(
        sender: CommandSender,
        deletes: Boolean = false,
        write: suspend (CrateWriter) -> CrateWriter.Result,
        saved: (CrateWriter.Result.Saved) -> Unit,
    ): Int {
        val writer = SlateAPI.crateWriter()
        val scope = SlateAPI.pluginScope()
        if (writer == null || scope == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        scope.launch {
            val result = write(writer)
            if (reportWrite(sender, result, deletes)) saved(result as CrateWriter.Result.Saved)
        }
        return Command.SINGLE_SUCCESS
    }

    /** [write] of the text of [edit] to its file, against the revision it started from. */
    fun save(sender: CommandSender, edit: CrateEdit, saved: (CrateWriter.Result.Saved) -> Unit): Int =
        write(sender, write = { it.save(edit) }, saved = saved)

    /**
     * Whether [result] put its file in effect, or, when [deletes], took it out of effect. When it did not, tells
     * [sender] why.
     */
    fun reportWrite(sender: CommandSender, result: CrateWriter.Result, deletes: Boolean = false): Boolean {
        val file = displayName(result.file)
        when (result) {
            is CrateWriter.Result.Saved -> return reportReload(sender, result.file, result.summary, deletes)
            is CrateWriter.Result.Invalid ->
                CommandMessages.chat(sender, MessageKeys.CRATE_WRITE_INVALID, mapOf("file" to file, "reason" to result.reason))
            is CrateWriter.Result.Conflict ->
                CommandMessages.chat(sender, MessageKeys.CRATE_WRITE_CONFLICT, mapOf("file" to file))
            is CrateWriter.Result.Failed ->
                CommandMessages.chat(sender, MessageKeys.CRATE_WRITE_FAILED, mapOf("file" to file, "reason" to result.reason))
        }
        return false
    }

    /**
     * Whether [summary] put [file] in effect, or, when [deletes], took it out of effect. When it did not, tells
     * [sender] why.
     */
    fun reportReload(sender: CommandSender, file: File, summary: ReloadSummary, deletes: Boolean = false): Boolean {
        val outcome = summary.fileOutcomes[file.path]
        val expected = if (deletes) ReloadFileStatus.REMOVED else ReloadFileStatus.UPDATED
        if (outcome?.status == expected) return true
        val reason = outcome?.details ?: outcome?.status?.name?.lowercase() ?: "the reload did not read it"
        CommandMessages.chat(
            sender,
            MessageKeys.CRATE_WRITE_NOT_LOADED,
            mapOf("file" to displayName(file), "reason" to reason),
        )
        return false
    }

    /** The path of [file] from the data folder, with `/` between the parts, such as `crates/gold.yml`. */
    fun displayName(file: File): String {
        val dataFolder = SlateAPI.plugin()?.dataFolder ?: return file.name
        val root = dataFolder.toPath().toAbsolutePath().normalize()
        val path = file.toPath().toAbsolutePath().normalize()
        return if (path.startsWith(root)) root.relativize(path).joinToString("/") else file.name
    }

    fun requireCrate(crateId: String): CrateDefinition? =
        SlateAPI.crateManager()?.byId(crateId)

    /**
     * Whether [crate] may be changed, with a warning to show for the change. An archived crate may not be changed,
     * except for its `state` when [changesState] is true, which is how an archived crate is restored.
     */
    fun mutability(
        crate: CrateDefinition,
        now: Instant = Instant.now(),
        changesState: Boolean = false,
    ): MutabilityDecision = when (crate.lifecycle.state) {
        CrateState.ARCHIVED ->
            if (changesState) MutabilityDecision(true) else MutabilityDecision(false, "Archived crates are immutable.")
        CrateState.DISABLED -> MutabilityDecision(true, "Editing a disabled crate. It cannot currently be opened.")
        CrateState.SEASONAL -> {
            if (crate.lifecycle.isOpenInSeason(now)) {
                MutabilityDecision(true)
            } else {
                MutabilityDecision(true, "Editing an out-of-season crate.")
            }
        }
        else -> MutabilityDecision(true)
    }
}
