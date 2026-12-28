package so.alaz.slate.crate

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.config.ConfigFileUpgrades
import so.alaz.slate.util.LogUtil

/**
 * What the crate file upgrade from layout version 0 does with the currency amounts of a crate file, as
 * [CrateFileUpgrades.steps] takes it.
 *
 * @property decimals the decimal places the amounts of every version 0 file are converted from, minor units of Slate
 *   0.6.0 to major units, or null when only a file that writes `config-version: 0` is converted
 * @property declaredDecimals the decimal places the amounts of a file that writes `config-version: 0` are converted
 *   from when [decimals] is null
 * @property refuseUnversioned whether a version 0 file that holds a currency amount and no usable `config-version`
 *   fails to load, as Slate cannot tell which unit its amounts are in
 */
data class AmountConversion(
    val decimals: Int?,
    val declaredDecimals: Int,
    val refuseUnversioned: Boolean,
) {
    companion object {
        /** Converts only a file that writes `config-version: 0`, with the 0.6.0 default decimal places. */
        val NONE = AmountConversion(null, CrateAmountUnits.DEFAULT_DECIMALS, refuseUnversioned = false)
    }
}

/**
 * The conversion of the currency amounts of the crate files in [cratesFolder] from the minor units of Slate 0.6.0 to
 * major units, decided once per start by [start] and given to each load as [conversion].
 *
 * While the conversion runs, the crates folder holds the file [FILE_NAME] with the decimal places it converts from.
 * [finishWhenDone] deletes that file after a load at which no crate file in the folder, subfolders included, still
 * has layout version 0, and from then on converts only a file that writes `config-version: 0`. The state is safe to
 * read from any thread.
 */
class CrateAmountUnits internal constructor(
    private val cratesFolder: Path?,
    initial: AmountConversion,
) {
    @Volatile
    private var conversion: AmountConversion = initial

    /** What the next load does with the currency amounts of a crate file of layout version 0. */
    fun conversion(): AmountConversion = conversion

    /**
     * Deletes [FILE_NAME] from the crates folder when it is there and no crate file in the folder or in any subfolder,
     * also when [recursive] is false, still has a layout version below [CrateFileUpgrades.MAJOR_UNITS_VERSION], as
     * [CrateFileUpgrades.olderFiles] reads it, and from then on converts no amount of a file without `config-version`.
     * Returns whether it deleted the file. When [recursive] is false, the version 0 files in subfolders are named in a
     * warning, as no load reads them. A folder that cannot be listed or a file that cannot be deleted is logged as a
     * warning and keeps the conversion running.
     */
    @Synchronized
    fun finishWhenDone(recursive: Boolean): Boolean {
        val folder = cratesFolder ?: return false
        val record = folder.resolve(FILE_NAME)
        if (!Files.exists(record)) return false
        val older = try {
            CrateFileUpgrades.olderFiles(folder, recursive = true, CrateFileUpgrades.MAJOR_UNITS_VERSION)
        } catch (failure: IOException) {
            LogUtil.warn("Could not read the crates folder to check that every crate file is converted: ${failure.message}")
            return false
        }
        if (older.isNotEmpty()) {
            val unloaded = if (recursive) emptyList() else older.filter { '/' in it }
            if (unloaded.isNotEmpty()) {
                LogUtil.warn(
                    "Crate files in subfolders of the crates folder are not loaded while crate-scan-recursive is " +
                        "false, so their currency amounts are not yet converted from the minor units of Slate 0.6.0: " +
                        "${unloaded.joinToString()}. The conversion keeps running until they are loaded, moved out " +
                        "of the crates folder or deleted.",
                )
            }
            return false
        }
        try {
            Files.deleteIfExists(record)
        } catch (failure: IOException) {
            LogUtil.warn("Could not delete ${record.fileName} from the crates folder: ${failure.message}")
            return false
        }
        conversion = conversion.copy(decimals = null, refuseUnversioned = false)
        LogUtil.info(
            "Every crate file holds its currency amounts in major units, so $FILE_NAME is deleted from the crates " +
                "folder and no amount is converted from now on",
        )
        return true
    }

    companion object {
        /** The file in the crates folder that records a running conversion and its decimal places. */
        const val FILE_NAME = ".currency-conversion"

        /** The decimal places of the minor units of Slate 0.6.0 when its `config.yml` did not set them. */
        const val DEFAULT_DECIMALS = 2

        private const val DECIMALS_KEY = "decimals"

        /** The `config-version` from which `config.yml` no longer holds `currency.vault.decimals`. */
        private const val WITHOUT_DECIMALS = ConfigFileUpgrades.WITHOUT_VAULT_CURRENCY_KEYS

        private val VERSION_TEXT = Regex("\\d{1,9}")

        private val RECORD_COMMENT = listOf(
            "Slate converts the currency amounts of crate files of config-version 0, or without one, from",
            "the minor units of Slate 0.6.0 with these decimal places, and deletes this file once every",
            "crate file in this folder and its subfolders has config-version 1 or later.",
        )

        /** Converts no amount but those of a file that writes `config-version: 0`, and writes nothing. */
        fun none(): CrateAmountUnits = CrateAmountUnits(null, AmountConversion.NONE)

        /**
         * Decides the conversion of the crate files in `crates` under [dataFolder] from its `config.yml`, which must
         * be read before that file is upgraded:
         * - no `config.yml`: a fresh install, which converts nothing and refuses a file with a currency amount and
         *   no `config-version`;
         * - a `config.yml` below `config-version` 2: the first start on a 0.6.0 folder, which writes [FILE_NAME] with
         *   the decimal places of that file and then converts every version 0 file;
         * - otherwise: converts every version 0 file with the decimal places [FILE_NAME] holds when the crates folder
         *   has it, and nothing otherwise.
         *
         * A file that writes `config-version: 0` is converted in every case, with the decimal places of the 0.6.0
         * `config.yml` or its `config.yml.v<N>.bak` copy, or [DEFAULT_DECIMALS].
         *
         * @throws IOException if [FILE_NAME] cannot be written
         */
        fun start(dataFolder: Path): CrateAmountUnits {
            val configFile = dataFolder.resolve("config.yml")
            val cratesFolder = dataFolder.resolve("crates")
            val record = cratesFolder.resolve(FILE_NAME)
            val legacy = legacyDecimals(configFile) ?: DEFAULT_DECIMALS
            if (!Files.exists(configFile)) {
                return CrateAmountUnits(cratesFolder, AmountConversion(null, legacy, refuseUnversioned = true))
            }
            val version = read(configFile)?.let { versionOf(it.get("config-version")) }
            if (version != null && version < WITHOUT_DECIMALS) {
                writeRecord(record, legacy)
                LogUtil.info(
                    "Converting the currency amounts of crate files from the minor units of Slate 0.6.0 with $legacy " +
                        "decimal places; crates/$FILE_NAME records this until every crate file is converted",
                )
                return CrateAmountUnits(cratesFolder, AmountConversion(legacy, legacy, refuseUnversioned = false))
            }
            if (!Files.exists(record)) return CrateAmountUnits(cratesFolder, AmountConversion(null, legacy, false))
            val recorded = recordedDecimals(record)
            val decimals = recorded ?: legacy
            if (recorded == null) {
                LogUtil.warn(
                    "crates/$FILE_NAME does not hold decimal places from 0 to 9 under $DECIMALS_KEY; the currency " +
                        "amounts of crate files of config-version 0, or without one, are converted with $decimals",
                )
            }
            LogUtil.info(
                "Converting the currency amounts of crate files of config-version 0, or without one, from the minor units of " +
                    "Slate 0.6.0 with $decimals decimal places, as crates/$FILE_NAME records",
            )
            return CrateAmountUnits(cratesFolder, AmountConversion(decimals, decimals, refuseUnversioned = false))
        }

        /**
         * The decimal places of the minor units the crate amounts were written in, read from [configFile] when it is
         * older than [WITHOUT_DECIMALS], and otherwise from the copy `config.yml.v<N>.bak` the config upgrade keeps beside
         * it, of the highest version N older than [WITHOUT_DECIMALS]. That is the `currency.vault.decimals` of
         * the file read when it is a whole number from 0 to 9, and [DEFAULT_DECIMALS] otherwise. Null when neither
         * file exists or can be read.
         */
        fun legacyDecimals(configFile: Path): Int? {
            val current = read(configFile) ?: return null
            if (current.getInt("config-version", 0) < WITHOUT_DECIMALS) return decimalsOf(current)
            return (WITHOUT_DECIMALS - 1 downTo 0).asSequence()
                .mapNotNull { read(configFile.resolveSibling("${configFile.fileName}.v$it.bak")) }
                .firstOrNull { it.getInt("config-version", 0) < WITHOUT_DECIMALS }
                ?.let(::decimalsOf)
        }

        private fun decimalsOf(yaml: YamlConfiguration): Int =
            (yaml.get("currency.vault.decimals") as? Int)?.takeIf { it in 0..9 } ?: DEFAULT_DECIMALS

        /** The decimal places [record] holds, or null when it cannot be read or holds none from 0 to 9. */
        private fun recordedDecimals(record: Path): Int? =
            (read(record)?.get(DECIMALS_KEY) as? Int)?.takeIf { it in 0..9 }

        private fun writeRecord(record: Path, decimals: Int) {
            val yaml = YamlConfiguration()
            yaml.set(DECIMALS_KEY, decimals)
            yaml.options().setHeader(RECORD_COMMENT)
            Files.createDirectories(record.parent)
            Files.writeString(record, yaml.saveToString(), StandardCharsets.UTF_8)
        }

        /** A layout version as `config.yml` holds it: a number, or text of a whole number, and 0 otherwise. */
        private fun versionOf(raw: Any?): Int = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().takeIf { VERSION_TEXT.matches(it) }?.toInt() ?: 0
            else -> 0
        }

        /** [file] parsed, or null when it is not a regular file or cannot be read. */
        private fun read(file: Path): YamlConfiguration? {
            if (!Files.isRegularFile(file)) return null
            val yaml = YamlConfiguration()
            return try {
                yaml.loadFromString(Files.readString(file))
                yaml
            } catch (_: IOException) {
                null
            } catch (_: InvalidConfigurationException) {
                null
            }
        }
    }
}
