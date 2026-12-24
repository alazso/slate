package so.alaz.slate.config

/** The `backups` section of `config.yml`. */
data class BackupsConfig(
    /**
     * `backups.crate-versions`: how many earlier versions of each crate file are kept in `backups/crates`, from
     * [MIN_CRATE_VERSIONS] to [MAX_CRATE_VERSIONS].
     */
    val crateVersions: Int = DEFAULT_CRATE_VERSIONS,
) {
    companion object {
        const val DEFAULT_CRATE_VERSIONS = 20
        const val MIN_CRATE_VERSIONS = 1
        const val MAX_CRATE_VERSIONS = 1000
    }
}
