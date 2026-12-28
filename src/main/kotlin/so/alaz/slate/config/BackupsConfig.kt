package so.alaz.slate.config

/** The `backups` section of `config.yml`. */
data class BackupsConfig(
    /**
     * `backups.crate-versions`: how many earlier versions of each crate file are kept in `backups/crates`, from
     * [MIN_CRATE_VERSIONS] to [MAX_CRATE_VERSIONS].
     */
    val crateVersions: Int = DEFAULT_CRATE_VERSIONS,
    /**
     * `backups.automatic-copies`: how many copies of each kind of backup Slate takes on its own are kept, from
     * [MIN_AUTOMATIC_COPIES] to [MAX_AUTOMATIC_COPIES]: the copies of a SQLite database taken before an upgrade of its
     * layout, and the copies taken before an upgrade of `config.yml` or a crate file. It is also the number an import
     * gives [so.alaz.slate.storage.AutomaticBackups.beforeImport].
     */
    val automaticCopies: Int = DEFAULT_AUTOMATIC_COPIES,
) {
    companion object {
        const val DEFAULT_CRATE_VERSIONS = 20
        const val MIN_CRATE_VERSIONS = 1
        const val MAX_CRATE_VERSIONS = 1000

        const val DEFAULT_AUTOMATIC_COPIES = 5
        const val MIN_AUTOMATIC_COPIES = 1
        const val MAX_AUTOMATIC_COPIES = 100
    }
}
