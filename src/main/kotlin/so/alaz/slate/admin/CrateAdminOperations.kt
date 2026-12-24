package so.alaz.slate.admin

import java.io.File
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.ReloadFileStatus

/**
 * Reusable crate management primitives shared by `/sla crate ...` and the admin GUI Crate Manager.
 *
 * Each method either succeeds or returns a typed failure so the caller can render an appropriate
 * message (chat or hotbar). Every file is written through the [CrateWriter] of the enabled Slate, which reloads
 * the crates it wrote. The methods read the crates folder, so call them off the server threads.
 */
object CrateAdminOperations {
    sealed class Result {
        data class Ok(val id: String) : Result()
        data class AlreadyExists(val id: String) : Result()

        /** [id] is not one a new crate file may take, as [ProbabilityCommandSupport.isAllowedCrateId] decides. */
        data class DisallowedId(val id: String) : Result()
        data class Missing(val id: String) : Result()

        /**
         * The write for [id] did not put its file in effect, or, when [deletes], did not take it out of effect, as
         * [result] says; [ProbabilityCommandSupport.reportWrite] tells why.
         */
        data class NotWritten(val id: String, val result: CrateWriter.Result, val deletes: Boolean = false) : Result()
        data class IoFailed(val id: String, val cause: Throwable) : Result()
    }

    data class ValidationSummary(
        val total: Int,
        val failed: Int,
        val failedIds: List<String>,
    )

    fun cratesDir(): File? {
        val plugin = SlateAPI.plugin() ?: return null
        return File(plugin.dataFolder, "crates").apply { mkdirs() }
    }

    /** The crate file the Crate Manager creates for [crateId]: one reward of one diamond. */
    fun defaultCrate(crateId: String): YamlConfiguration = YamlConfiguration().apply {
        set(CrateFileUpgrades.VERSION_KEY, CrateFileUpgrades.CURRENT_VERSION)
        set("name", crateId)
        set("selection.mode", "weighted")
        set("selection.structure", "flat")
        set("requiredKeys", 1)
        set("key.material", "TRIPWIRE_HOOK")
        set("prizes.default.name", "Default Reward")
        set("prizes.default.weight", 1)
        set("prizes.default.items", listOf("DIAMOND"))
    }

    suspend fun createDefault(crateId: String): Result = create(crateId, defaultCrate(crateId))

    /** Writes [yaml] as the new crate file of [crateId] in the crates folder. */
    suspend fun create(crateId: String, yaml: YamlConfiguration): Result {
        if (crateId.isBlank()) return Result.IoFailed(crateId, IllegalArgumentException("blank id"))
        val dir = cratesDir() ?: return notInitialized(crateId)
        if (!ProbabilityCommandSupport.isAllowedCrateId(crateId, dir)) return Result.DisallowedId(crateId)
        if (ProbabilityCommandSupport.findCrateFile(crateId) != null) return Result.AlreadyExists(crateId)
        val writer = SlateAPI.crateWriter() ?: return notInitialized(crateId)
        return outcome(crateId, writer.create(File(dir, "${crateId}.yml"), yaml.saveToString()))
    }

    /** Writes the crate file of [sourceId] as the new crate file of [targetId], beside it. */
    suspend fun clone(sourceId: String, targetId: String): Result {
        if (targetId.isBlank()) return Result.IoFailed(targetId, IllegalArgumentException("blank id"))
        val dir = cratesDir() ?: return notInitialized(targetId)
        val source = ProbabilityCommandSupport.findCrateFile(sourceId) ?: return Result.Missing(sourceId)
        if (!ProbabilityCommandSupport.isAllowedCrateId(targetId, dir, source.parentFile)) return Result.DisallowedId(targetId)
        if (ProbabilityCommandSupport.findCrateFile(targetId) != null) return Result.AlreadyExists(targetId)
        val writer = SlateAPI.crateWriter() ?: return notInitialized(targetId)
        return outcome(targetId, writer.copy(source, File(source.parentFile, "${targetId}.yml")))
    }

    /** Moves the crate file of [oldId] to the crate file of [newId], beside it. */
    suspend fun rename(oldId: String, newId: String): Result {
        if (newId.isBlank()) return Result.IoFailed(newId, IllegalArgumentException("blank id"))
        val dir = cratesDir() ?: return notInitialized(newId)
        val source = ProbabilityCommandSupport.findCrateFile(oldId) ?: return Result.Missing(oldId)
        if (!ProbabilityCommandSupport.isAllowedCrateId(newId, dir, source.parentFile)) return Result.DisallowedId(newId)
        if (ProbabilityCommandSupport.findCrateFile(newId) != null) return Result.AlreadyExists(newId)
        val writer = SlateAPI.crateWriter() ?: return notInitialized(newId)
        return outcome(newId, writer.rename(source, File(source.parentFile, "${newId}.yml")))
    }

    /** Deletes the crate file of [crateId]. */
    suspend fun delete(crateId: String): Result {
        val file = ProbabilityCommandSupport.findCrateFile(crateId) ?: return Result.Missing(crateId)
        val writer = SlateAPI.crateWriter() ?: return notInitialized(crateId)
        return outcome(crateId, writer.delete(file), deletes = true)
    }

    private fun outcome(crateId: String, result: CrateWriter.Result, deletes: Boolean = false): Result {
        val expected = if (deletes) ReloadFileStatus.REMOVED else ReloadFileStatus.UPDATED
        val done = result is CrateWriter.Result.Saved && result.outcome?.status == expected
        return if (done) Result.Ok(crateId) else Result.NotWritten(crateId, result, deletes)
    }

    private fun notInitialized(crateId: String): Result =
        Result.IoFailed(crateId, IllegalStateException("plugin not initialized"))

    fun validateAll(): ValidationSummary {
        val crates = SlateAPI.crateManager()?.all().orEmpty()
        val validator = so.alaz.slate.config.ConfigValidator()
        val failures = mutableListOf<String>()
        for (crate in crates) {
            val loaded = ProbabilityCommandSupport.loadCrateFile(crate.id) ?: continue
            val result = validator.validate(loaded.first, loaded.second)
            if (!result.isValid) failures += crate.id
        }
        return ValidationSummary(total = crates.size, failed = failures.size, failedIds = failures)
    }
}
