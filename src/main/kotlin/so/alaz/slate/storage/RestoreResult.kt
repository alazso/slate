package so.alaz.slate.storage

import java.nio.file.Path

/** What [TaffyStorage.restore] did. */
sealed interface RestoreResult {
    /** The database was replaced and storage runs on it. [previous] is the copy of the database it replaced. */
    data class Restored(val previous: Path) : RestoreResult

    /** Another restore was running, and nothing changed. */
    data object Busy : RestoreResult

    /** The database was not replaced, or was put back as it was, and storage runs on it, after [failure]. */
    data class NotRestored(val failure: Throwable) : RestoreResult

    /**
     * Storage is not running after [failure]: it was not running, could not start again, or Slate disabled. The
     * database file holds the database as it was before the restore, unless putting it back failed, which [failure]
     * holds as a suppressed exception.
     */
    data class Stopped(val failure: Throwable) : RestoreResult
}
