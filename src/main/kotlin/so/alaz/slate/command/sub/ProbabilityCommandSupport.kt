package so.alaz.slate.command.sub

import com.mojang.brigadier.StringReader
import java.io.File
import java.nio.file.Files
import java.time.Instant
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateState
import so.alaz.slate.crate.ReloadFileStatus

internal object ProbabilityCommandSupport {
    private const val CRATE_FILE_SUFFIX = ".yml"

    /** The refusal of a crate id that [isAllowedCrateId] rejects, a MiniMessage template with the id as `{crate}`. */
    const val DISALLOWED_CRATE_ID_MESSAGE =
        "<red>'{crate}' can't be a crate id: Slate skips crate files whose names start with a dot.</red>"

    data class SaveReloadResult(
        val success: Boolean,
        val message: String? = null,
    )

    data class MutabilityDecision(
        val allowed: Boolean,
        val warning: String? = null,
    )

    /**
     * The crate file of [crateId] in the crates folder, matched by file name in any letter case. The files and
     * subfolders the crate loader reads are searched: a name that starts with a dot is skipped, and with
     * `crateScanRecursive` a subfolder reached through a symbolic link is not entered.
     */
    fun findCrateFile(crateId: String): File? {
        val plugin = SlateAPI.plugin() ?: return null
        val recursive = SlateAPI.configManager()?.current?.crateScanRecursive == true
        val cratesDir = File(plugin.dataFolder, "crates")
        if (!cratesDir.exists()) return null
        val candidates = if (recursive) {
            cratesDir.walkTopDown()
                .onEnter { it == cratesDir || (!it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath())) }
                .filter { it.isFile && isCrateFileName(it.name) }
        } else {
            cratesDir.listFiles { file -> file.isFile && isCrateFileName(file.name) }?.asSequence().orEmpty()
        }
        return candidates.firstOrNull { it.nameWithoutExtension.equals(crateId, ignoreCase = true) }
    }

    /**
     * Whether a new crate file may take the id [crateId]. The id must be one or more of the characters Brigadier's
     * `word()` argument accepts (ASCII letters, digits, `_`, `-`, `.` and `+`), so it holds no path separator, and must
     * not start with a dot, as the crate loader and [findCrateFile] skip a file whose name starts with one. When
     * [cratesDir] is given, the crate file of [crateId] in [folder], [cratesDir] itself by default, must also sit inside
     * [cratesDir] once both paths are made absolute and normalized.
     */
    fun isAllowedCrateId(crateId: String, cratesDir: File? = null, folder: File? = cratesDir): Boolean {
        if (crateId.isEmpty() || crateId.startsWith(".")) return false
        if (!crateId.all(StringReader::isAllowedInUnquotedString)) return false
        if (cratesDir == null) return true
        val root = cratesDir.toPath().toAbsolutePath().normalize()
        val file = File(folder ?: cratesDir, crateId + CRATE_FILE_SUFFIX).toPath().toAbsolutePath().normalize()
        return file.startsWith(root)
    }

    private fun isCrateFileName(name: String): Boolean =
        !name.startsWith(".") && name.length > CRATE_FILE_SUFFIX.length &&
            name.endsWith(CRATE_FILE_SUFFIX, ignoreCase = true)

    fun loadCrateFile(crateId: String): Pair<File, YamlConfiguration>? {
        val file = findCrateFile(crateId) ?: return null
        return file to YamlConfiguration.loadConfiguration(file)
    }

    fun saveAndReload(file: File, yaml: YamlConfiguration): SaveReloadResult {
        yaml.save(file)
        val summary = SlateAPI.crateManager()?.reload() ?: return SaveReloadResult(false, "Crate manager unavailable during reload.")
        val outcome = summary.fileOutcomes[file.path]
        return when (outcome?.status) {
            ReloadFileStatus.UPDATED -> SaveReloadResult(true)
            ReloadFileStatus.RETAINED_LAST_GOOD -> SaveReloadResult(false, "Reload retained the previous crate config. Changes were invalid.")
            ReloadFileStatus.FAILED -> SaveReloadResult(false, "Reload failed for this crate file.")
            ReloadFileStatus.REMOVED -> SaveReloadResult(false, "Crate file was removed during reload.")
            null -> SaveReloadResult(false, "Reload did not report an outcome for the edited crate file.")
        }
    }

    fun requireCrate(crateId: String): CrateDefinition? =
        SlateAPI.crateManager()?.byId(crateId)

    fun mutability(crate: CrateDefinition, now: Instant = Instant.now()): MutabilityDecision = when (crate.lifecycle.state) {
        CrateState.ARCHIVED -> MutabilityDecision(false, "Archived crates are immutable.")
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
