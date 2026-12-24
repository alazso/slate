package so.alaz.slate.crate

import so.alaz.slate.config.ValidationResult

data class ReloadSummary(
    val filesTotal: Int,
    val filesUpdated: Int,
    val filesRetained: Int,
    val filesFailed: Int,
    val filesRemoved: Int,
    val cratesLoaded: Int,
    val cratesFailed: Int,
    val cratePerFileResults: Map<String, ValidationResult>,
    val fileOutcomes: Map<String, ReloadFileOutcome>,
) {
    val isSuccess: Boolean get() = cratesFailed == 0
}

/**
 * What a reload did with one crate file: its [status], the id of the crate in effect from it, the reason it did not
 * load in [details], and in [lastGoodCopy] the copy in the data folder, such as `backups/crates/last-good/gold.yml`,
 * its crate was loaded from in its place.
 */
data class ReloadFileOutcome(
    val status: ReloadFileStatus,
    val crateId: String? = null,
    val details: String? = null,
    val lastGoodCopy: String? = null,
)

enum class ReloadFileStatus {
    UPDATED,
    RETAINED_LAST_GOOD,
    FAILED,
    REMOVED,
}
