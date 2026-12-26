package so.alaz.slate.admin

import java.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigReloadResult
import so.alaz.slate.crate.ReloadFileStatus
import so.alaz.slate.crate.ReloadSummary
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.display.DisplayService
import so.alaz.slate.item.SlateCustomItems
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.slate.storage.RestoreResult
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.storage.Dialect

/**
 * Reusable admin operations shared by `/slate reload`, `/slate backup`, `/slate restore` and the admin GUI buttons.
 *
 * Extracting this keeps the chat commands and the GUI panel as two thin frontends over the same
 * logic instead of duplicating procedure inside click handlers.
 */
object AdminActions {
    /**
     * @property configFailure the line of [ConfigReloadResult.failure] when `config.yml` did not reload, so the
     *     settings in effect stay, or null
     * @property restartPending the `config.yml` keys of [ConfigReloadResult.restartPending], which wait for a restart
     */
    data class ReloadResult(
        val success: Boolean,
        val crateSummary: ReloadSummary?,
        val configValid: Boolean,
        val failedFiles: List<String>,
        val retained: Int,
        val configFailure: String? = null,
        val restartPending: List<String> = emptyList(),
    )

    /** The label of the copies [backup] takes, as Taffy writes it into their file names. */
    const val BACKUP_LABEL = "admin"

    sealed class BackupResult {
        /** Storage runs on a server of [database], which Slate does not copy. */
        data class ServerDatabase(val database: String) : BackupResult()
        data class Created(val file: Path) : BackupResult()
        data class Failed(val error: Throwable) : BackupResult()
    }

    data class HealthReport(
        val crateCount: Int,
        val onlineCount: Int,
        val debug: Boolean,
    )

    /**
     * Takes the automatic backups of [so.alaz.slate.SlatePlugin.backUpBeforeReload] and reloads `config.yml` through
     * [so.alaz.slate.config.ConfigManager.reload] on [io], which reads the file, then runs [reload] with its result on
     * the global region thread through [globalDispatcher] and returns the result. Taffy detects the custom item
     * plugins and WorldGuard on that thread, and the crate items are checked after the detection, so the rest of the
     * reload runs there, also when it is asked for from a player's region thread or a coroutine. A coroutine whose
     * reload the global region thread does not take, because Slate is disabling, is cancelled.
     */
    suspend fun reloadOnGlobalThread(
        globalDispatcher: CoroutineDispatcher,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): ReloadResult {
        val config = withContext(io) {
            SlateAPI.plugin()?.backUpBeforeReload()
            SlateAPI.configManager()?.reload()
        }
        return withContext(globalDispatcher) { reload(config) }
    }

    /**
     * Logs the errors of [config], the reload of `config.yml` that ran before, detects the custom item plugins again
     * through [SlateCustomItems.detect] and WorldGuard through [so.alaz.slate.SlatePlugin.detectRegions], then reloads
     * the crates, the probability variables, the messages and the crate displays, clears the placeholder cache, and
     * delivers the queued physical key gives of the online players. Call on the global region thread, as
     * [reloadOnGlobalThread] does.
     */
    fun reload(config: ConfigReloadResult?): ReloadResult {
        config?.validation?.errors?.forEach(LogUtil::validationError)
        SlateAPI.plugin()?.detectCustomItems()
        SlateAPI.plugin()?.detectRegions()
        val summary = SlateAPI.crateManager()?.reload()
            ?: return ReloadResult(
                success = false,
                crateSummary = null,
                configValid = config?.applied != false,
                failedFiles = emptyList(),
                retained = 0,
                configFailure = config?.failure,
                restartPending = config?.restartPending.orEmpty(),
            )
        ProbabilityVariableService.clearCache()
        SlateAPI.messages()?.reload()
        SlateAPI.displayService()?.reloadDisplays()
        SlateAPI.plugin()?.clearPlaceholderCache()
        SlateAPI.plugin()?.deliverQueuedKeyGives()
        val failedFiles = summary.fileOutcomes
            .filterValues { it.status == ReloadFileStatus.FAILED }
            .keys
            .toList()
        val retained = summary.fileOutcomes.count { it.value.status == ReloadFileStatus.RETAINED_LAST_GOOD }
        return ReloadResult(
            success = true,
            crateSummary = summary,
            configValid = config?.applied != false,
            failedFiles = failedFiles,
            retained = retained,
            configFailure = config?.failure,
            restartPending = config?.restartPending.orEmpty(),
        )
    }

    /**
     * Copies the SQLite database of [storage] into its backup folder with [TaffyStorage.backup], under [BACKUP_LABEL].
     * A failure is logged with its stack trace and reported.
     */
    suspend fun backup(storage: TaffyStorage): BackupResult {
        if (storage.dialect != Dialect.SQLITE) return BackupResult.ServerDatabase(storage.databaseName)
        return try {
            BackupResult.Created(storage.backup(BACKUP_LABEL))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("storage", "Could not back up the SQLite database", failure)
            BackupResult.Failed(failure)
        }
    }

    /**
     * Restores the SQLite database of [storage] from [backup] with [TaffyStorage.restore] and logs the outcome. Once
     * storage runs again, it reads the crate anchors into [anchors] and rebuilds the crate displays of [displays], so
     * both match the database storage runs on.
     *
     * @param started called as [TaffyStorage.restore] calls it, once the restore has begun
     * @throws IllegalStateException if [storage] runs on MySQL, MariaDB or PostgreSQL
     */
    suspend fun restore(
        storage: TaffyStorage,
        backup: Path,
        anchors: AnchorService?,
        displays: DisplayService?,
        started: () -> Unit = {},
    ): RestoreResult {
        val result = storage.restore(backup, started)
        val restored = "${TaffyStorage.BACKUP_FOLDER}/${backup.fileName}"
        when (result) {
            is RestoreResult.Restored -> LogUtil.info(
                "Restored the database from $restored. The database it replaced is in " +
                    "${TaffyStorage.BACKUP_FOLDER}/${result.previous.fileName}.",
            )
            is RestoreResult.Busy -> Unit
            is RestoreResult.NotRestored -> LogUtil.error(
                "storage",
                "Did not restore the database from $restored. Slate runs on the database as it was.",
                result.failure,
            )
            is RestoreResult.Stopped -> LogUtil.error(
                "storage",
                "Did not restore the database from $restored, and Slate's storage is not running. The database as " +
                    "it was before the restore is the newest ${TaffyStorage.BACKUP_FOLDER}/manual-" +
                    "${TaffyStorage.PRE_RESTORE_LABEL}-<time>.db file. Restart the server.",
                result.failure,
            )
        }
        if (result is RestoreResult.Restored || result is RestoreResult.NotRestored) refresh(anchors, displays)
        return result
    }

    private suspend fun refresh(anchors: AnchorService?, displays: DisplayService?) {
        try {
            anchors?.warmCache()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("storage", "Could not read the crate anchors after the restore", failure)
            return
        }
        displays?.reloadDisplays()
    }

    fun health(): HealthReport {
        val crateCount = SlateAPI.crateManager()?.all()?.size ?: 0
        val online = SlateAPI.plugin()?.server?.onlinePlayers?.size ?: 0
        val debug = SlateAPI.plugin()?.configManager?.debug?.isOn ?: false
        return HealthReport(crateCount = crateCount, onlineCount = online, debug = debug)
    }
}
