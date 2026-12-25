package so.alaz.slate.admin

import java.io.File
import java.util.function.Supplier
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.future.await
import org.bukkit.Bukkit
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.ProbabilityCommandSupport
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.ReloadFileStatus
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ThreadTag

/**
 * Reusable crate management primitives shared by `/sla crate ...` and the admin GUI Crate Manager.
 *
 * Each method either succeeds or returns a typed failure so the caller can render an appropriate
 * message (chat or hotbar). Every file is written through the [CrateWriter] of the enabled Slate, which reloads
 * the crates it wrote. The methods read the crates folder, so call them off the server threads.
 */
object CrateAdminOperations {
    sealed class Result {
        /**
         * The operation on [id] is done. A [delete] removed [anchorsRemoved] anchors with it, and kept
         * [anchorsInUnloadedWorlds], the anchors of the deleted crate in worlds not loaded on this server.
         */
        data class Ok(
            val id: String,
            val anchorsRemoved: Int = 0,
            val anchorsInUnloadedWorlds: List<CrateAnchor> = emptyList(),
        ) : Result()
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

        /** The crate file of [id] was deleted, and the anchors of its crate could not be removed, for [cause]. */
        data class AnchorsKept(val id: String, val cause: Throwable) : Result()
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
        set("required-keys", 1)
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

    /**
     * Deletes the crate file of [crateId] once its text is kept in the versions folder. When no crate of the file's id
     * is in effect on this server afterwards and no other crate file of that id is in the crates folder, the anchors of
     * that id in the worlds loaded on this server are removed from storage, for every server sharing it, with the
     * displays Slate drew for them on this server. [Result.Ok] gives how many anchors were removed, and the anchors of
     * that id kept in worlds not loaded on this server.
     */
    suspend fun delete(crateId: String): Result {
        val file = ProbabilityCommandSupport.findCrateFile(crateId) ?: return Result.Missing(crateId)
        val writer = SlateAPI.crateWriter() ?: return notInitialized(crateId)
        val deleted = outcome(crateId, writer.delete(file), deletes = true)
        if (deleted !is Result.Ok) return deleted
        return removeAnchors(crateId, file.nameWithoutExtension)
    }

    /**
     * Removes the anchors of the crate [deletedId], whose file the delete of [crateId] removed, in the worlds loaded on
     * this server, with their displays, unless a crate of that id is still in effect or a crate file of that id is
     * still in the crates folder.
     */
    private suspend fun removeAnchors(crateId: String, deletedId: String): Result {
        if (SlateAPI.crateManager()?.byId(deletedId) != null) return Result.Ok(crateId)
        if (ProbabilityCommandSupport.hasCrateFileOf(deletedId)) return Result.Ok(crateId)
        val anchors = SlateAPI.anchorService() ?: return Result.Ok(crateId)
        val scheduler = SlateAPI.scheduler() ?: return Result.Ok(crateId)
        val removal = try {
            anchors.removeAnchors(deletedId, loadedWorldKeys(scheduler))
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            LogUtil.error("anchor.remove", "Could not remove the anchors of the deleted crate $deletedId", failure)
            return Result.AnchorsKept(crateId, failure)
        }
        SlateAPI.displayService()?.removeCrateDisplays(deletedId, removal.removed)
        return Result.Ok(crateId, removal.removed.size, removal.kept)
    }

    /** The keys of the worlds loaded on this server, read on the global region thread of [dispatcher]. */
    private suspend fun loadedWorldKeys(dispatcher: Dispatcher): Set<String> =
        dispatcher.dispatch(
            ThreadTag.GLOBAL,
            Supplier { Bukkit.getWorlds().mapTo(HashSet()) { it.key.asString() } },
        ).await()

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
