package so.alaz.slate.crate

import java.nio.file.Path
import java.util.logging.Logger
import so.alaz.taffy.config.ConfigUpgrade
import so.alaz.taffy.config.YamlFolder

/**
 * The layout version of a crate file and the steps that bring an older file to it.
 *
 * A crate file holds its version under [VERSION_KEY]. A file without a usable one is version 0, as every crate file
 * written before the key existed is.
 */
object CrateFileUpgrades {
    /** The key that holds the layout version of a crate file. */
    const val VERSION_KEY = "config-version"

    /** The layout version this build reads, and the version of every crate file it writes. */
    const val CURRENT_VERSION = 1

    /**
     * Leaves the `amount` of every currency cost and grant of a version 0 file as written, in minor units, the unit
     * [CrateManager] reads.
     */
    private val convertCurrencyAmounts: (ConfigUpgrade.Keys) -> Unit = {}

    /** The steps a [YamlFolder] runs on an older crate file before it is parsed, each under the version it upgrades from. */
    val steps: ConfigUpgrade = ConfigUpgrade.none()
        .from(0) { keys ->
            keys.move("crate-version", VERSION_KEY)
            convertCurrencyAmounts(keys)
        }

    /**
     * A reader of the crate files in [folder] that upgrades an older file in place, keeping the previous one as
     * `<file name>.v<N>.bak` beside it, and refuses a file newer than [CURRENT_VERSION]. A file that is not UTF-8 is
     * read with each such byte as U+FFFD, and [encodingWarnings] receives one line naming the file.
     *
     * @param recursive whether the files in subfolders are read too
     */
    fun folder(folder: Path, logger: Logger, recursive: Boolean, encodingWarnings: (String) -> Unit): YamlFolder =
        YamlFolder(folder, logger, VERSION_KEY, CURRENT_VERSION, steps, recursive).lenient { encodingWarnings(it) }
}
