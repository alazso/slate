package so.alaz.slate.crate

import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.logging.Logger
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.slate.config.RenamedSetting
import so.alaz.slate.config.RenamedSettings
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
    const val CURRENT_VERSION = 2

    /** The layout version from which the currency amounts of a crate file are in major units. */
    const val MAJOR_UNITS_VERSION = 1

    /** The layout version from which every setting of a crate file has a kebab-case name. */
    const val KEBAB_CASE_VERSION = 2

    /** The key that held the layout version of a crate file before [VERSION_KEY]. */
    private const val PREVIOUS_VERSION_KEY = "crate-version"

    /** The most digits of a version written as text, as [YamlFolder] reads it. */
    private val VERSION_TEXT = Regex("\\d{1,9}")

    /** The settings renamed at [KEBAB_CASE_VERSION], each path before it with its path from it. */
    private val RENAMED = listOf(
        "requiredKeys" to "required-keys",
        "maxPulls" to "max-pulls",
        "allowedWorlds" to "allowed-worlds",
        "requirements.regions.requireWorldGuard" to "requirements.regions.require-worldguard",
        "pity.opensRequired" to "pity.opens-required",
        "pity.guaranteedTier" to "pity.guaranteed-tier",
        "key.providerItemId" to "key.item-id",
        "key.customModelData" to "key.custom-model-data",
        "key.customItemId" to "key.item-model",
    )

    /** The settings of each prize under `prizes` renamed at [KEBAB_CASE_VERSION]. */
    private val RENAMED_IN_PRIZE = listOf("broadcastMessage" to "broadcast-message")

    /** The keys of each item map of a prize's `items` list renamed at [KEBAB_CASE_VERSION]. */
    private val RENAMED_IN_ITEM = listOf(
        "adapter" to "provider",
        "itemId" to "item-id",
        "customModelData" to "custom-model-data",
    )

    /** A setting of one prize, such as `prizes.gold.broadcastMessage`: the prize id and the setting. */
    private val PRIZE_SETTING = Regex("prizes\\.([^.]+)\\.([^.]+)")

    /**
     * The steps a [YamlFolder] runs on an older crate file before it is parsed, each under the version it upgrades
     * from. The step from version 0 renames `crate-version` to [VERSION_KEY] and treats the `amount` of every
     * `type: currency` entry under `costs` and under `prizes.<id>.grants` as [conversion] says:
     * - when it gives decimal places for the file, from [AmountConversion.decimals], or from
     *   [AmountConversion.declaredDecimals] for a file that writes `config-version: 0`, each amount is converted from
     *   minor units to major units: it is truncated to a whole number of minor units, as Slate 0.6.0 read it, and
     *   divided by 10 to the power of those decimal places, so `1050` with 2 decimals becomes `10.5`;
     * - otherwise, with [AmountConversion.refuseUnversioned], a file that holds an amount fails to load with an error
     *   that names the first one and asks for `config-version: 0` or `config-version: 1`;
     * - otherwise each amount stays as written.
     *
     * The step from version 1 renames each setting to its kebab-case name, keeping its value and comments, as
     * [readOldNames] lists them. A setting the file also sets under its new name keeps the value under its old name,
     * which is the name in effect in a file of version 1, and the value under the new name is dropped.
     *
     * [notes] receives, for the file being upgraded and before its parser sees it, one line for each amount that was
     * not a whole number of minor units, one line naming the amounts of a file without `config-version` that stay as
     * written, and one line naming the settings the step from version 1 renamed, with both values of a setting set under
     * both names.
     */
    fun steps(conversion: AmountConversion, notes: (String) -> Unit = {}): ConfigUpgrade = ConfigUpgrade.none()
        .from(0) { keys ->
            val yaml = keys.yaml()
            val declared = writesVersionZero(yaml.get(VERSION_KEY))
            val decimals = conversion.decimals ?: conversion.declaredDecimals.takeIf { declared }
            if (decimals == null) {
                val amounts = currencyAmounts(yaml).map { it.setting }
                if (amounts.isNotEmpty() && conversion.refuseUnversioned) throw UnknownAmountUnit(amounts.first())
                if (amounts.isNotEmpty()) {
                    notes(
                        "has no config-version, so its currency amounts (${amounts.joinToString()}) are read as " +
                            "written, in the economy's money. If they are in the minor units of Slate 0.6.0, " +
                            "put back the previous file, kept beside it with .v0.bak added to its name, and write " +
                            "config-version: 0 in it to convert them",
                    )
                }
            }
            keys.move(PREVIOUS_VERSION_KEY, VERSION_KEY)
            if (decimals != null) {
                convertCurrencyAmounts(yaml, decimals, notes)
            }
        }
        .from(KEBAB_CASE_VERSION - 1) { keys ->
            val renamed = rename(keys.yaml(), keys::move, keys::remove)
            if (renamed.isNotEmpty()) notes(RenamedSettings.upgradeNote(renamed))
        }

    /**
     * Moves each setting of [yaml] under a name from before [KEBAB_CASE_VERSION] to its kebab-case name, keeping its
     * value and comments, and gives one [RenamedSetting] for each, for a file read at [CURRENT_VERSION] that still uses
     * them. The renamed settings are `requiredKeys`, `maxPulls`, `allowedWorlds`,
     * `requirements.regions.requireWorldGuard` (to `require-worldguard`), `pity.opensRequired`, `pity.guaranteedTier`,
     * `key.providerItemId` (to `key.item-id`), `key.customModelData`, `key.customItemId` (to `key.item-model`), the
     * `broadcastMessage` of each prize, and the `adapter` (to `provider`), `itemId` (to `item-id`) and
     * `customModelData` of each item map in a prize's `items` list. A setting moved under its new name is written after
     * the settings of its section, and an item map keeps the place of each key. A renamed setting the file also sets
     * under its new name is dropped, and the value under the new name is kept.
     */
    fun readOldNames(yaml: YamlConfiguration): List<RenamedSetting> =
        rename(yaml, { from, to -> RenamedSettings.move(yaml, from, to) }, null)

    /**
     * The name of the setting at [path] in a crate file of [CURRENT_VERSION]: the kebab-case name of a setting
     * [readOldNames] renames, such as `required-keys` for `requiredKeys`, or [path] itself.
     */
    fun currentName(path: String): String {
        RENAMED.firstOrNull { it.first == path }?.let { return it.second }
        val prize = PRIZE_SETTING.matchEntire(path) ?: return path
        val (id, setting) = prize.destructured
        val renamed = RENAMED_IN_PRIZE.firstOrNull { it.first == setting }?.second ?: return path
        return "prizes.$id.$renamed"
    }

    /**
     * Renames the settings [readOldNames] lists in [yaml], the sections through [move]. A setting set under both names
     * keeps the value under its new name, or with [remove], which removes a key of a section, the value under its old
     * name.
     */
    private fun rename(
        yaml: YamlConfiguration,
        move: (String, String) -> Boolean,
        remove: ((String) -> Boolean)?,
    ): List<RenamedSetting> {
        val renamed = RenamedSettings.moveAll(yaml, RENAMED, move, remove).toMutableList()
        yaml.getConfigurationSection("prizes")?.getKeys(false)?.forEach { id ->
            renamed += RenamedSettings.moveAll(
                yaml,
                RENAMED_IN_PRIZE.map { (from, to) -> "prizes.$id.$from" to "prizes.$id.$to" },
                move,
                remove,
            )
            renamed += renameItemKeys(yaml, "prizes.$id.items", keepOld = remove != null)
        }
        return renamed
    }

    /**
     * Renames the keys of each item map in the list at [path]. A key set under both names keeps its new name's place
     * and value, or with [keepOld] its old name's place and value.
     */
    private fun renameItemKeys(yaml: YamlConfiguration, path: String, keepOld: Boolean): List<RenamedSetting> {
        val items = yaml.getList(path) ?: return emptyList()
        val renamed = mutableListOf<RenamedSetting>()
        val written = items.mapIndexed { index, item ->
            if (item !is Map<*, *> || RENAMED_IN_ITEM.none { (from, _) -> item.containsKey(from) }) return@mapIndexed item
            val copy = LinkedHashMap<Any?, Any?>()
            item.forEach { (key, value) ->
                val to = RENAMED_IN_ITEM.firstOrNull { it.first == key }?.second
                val replaced = keepOld && RENAMED_IN_ITEM.any { (from, new) -> new == key && item.containsKey(from) }
                when {
                    to != null -> {
                        val both = if (item.containsKey(to)) {
                            val old = RenamedSettings.shown(value)
                            val new = RenamedSettings.shown(item[to])
                            if (keepOld) {
                                RenamedSetting.BothNames(kept = old, dropped = new)
                            } else {
                                RenamedSetting.BothNames(kept = new, dropped = old)
                            }
                        } else {
                            null
                        }
                        if (both == null || keepOld) copy[to] = value
                        renamed += RenamedSetting("$path[$index].$key", "$path[$index].$to", both)
                    }
                    replaced -> Unit
                    else -> copy[key] = value
                }
            }
            copy
        }
        if (renamed.isNotEmpty()) yaml.set(path, written)
        return renamed
    }

    /**
     * A reader of the crate files in [folder] that upgrades an older file in place through [steps] with [conversion]
     * and [notes], keeping the previous one as `<file name>.v<N>.bak` beside it, and refuses a file newer than
     * [CURRENT_VERSION]. A file that is not UTF-8 is read with each such byte as U+FFFD, and [encodingWarnings]
     * receives one line naming the file.
     *
     * @param recursive whether the files in subfolders are read too
     */
    fun folder(
        folder: Path,
        logger: Logger,
        recursive: Boolean,
        conversion: AmountConversion,
        notes: (String) -> Unit,
        encodingWarnings: (String) -> Unit,
    ): YamlFolder =
        YamlFolder(folder, logger, VERSION_KEY, CURRENT_VERSION, steps(conversion, notes), recursive)
            .lenient { encodingWarnings(it) }

    /**
     * The text a [YamlFolder] puts before the message of the error a file refused by
     * [AmountConversion.refuseUnversioned] fails to load with.
     */
    const val UNKNOWN_UNIT_PREFIX = "the step that upgrades it from version 0 failed: UnknownAmountUnit "

    /**
     * Whether a crate file in [folder] has a layout version older than [CURRENT_VERSION] on the disk. The files are
     * the ones [folder] reads: a name that ends in `.yml` in any letter case and does not start with a dot, and with
     * [recursive] also those in subfolders whose name does not start with a dot, not entered through a symbolic link.
     * A file that cannot be read or is not valid YAML counts as older. A folder that does not exist holds none.
     *
     * @throws IOException if a folder cannot be listed
     */
    fun anyOlder(folder: Path, recursive: Boolean): Boolean = olderFiles(folder, recursive).isNotEmpty()

    /**
     * The crate files [anyOlder] reads in [folder] that have a layout version older than [version], as paths relative
     * to [folder] with `/` between their names, in sorted order.
     *
     * @throws IOException if a folder cannot be listed
     */
    fun olderFiles(folder: Path, recursive: Boolean, version: Int = CURRENT_VERSION): List<String> =
        collect(folder, recursive) { (versionOf(it) ?: 0) < version }

    /**
     * The crate files [anyOlder] reads in [folder] that the [YamlFolder] of the function `folder` upgrades when it
     * loads them: those saved as UTF-8 that are valid YAML with a layout version older than [CURRENT_VERSION], as
     * paths relative to [folder] with `/` between their names, in sorted order. A file that cannot be read or is not
     * valid YAML fails to load, and the [YamlFolder] saves no upgrade of a file that is not saved as UTF-8, so neither
     * is among them.
     *
     * @throws IOException if a folder cannot be listed
     */
    fun upgradedFiles(folder: Path, recursive: Boolean): List<String> = collect(folder, recursive, ::upgrades)

    /**
     * Whether the [YamlFolder] of the function `folder` upgrades the crate file [file] when it loads it, as
     * [upgradedFiles] counts a file: it is saved as UTF-8 and is valid YAML with a layout version older than
     * [CURRENT_VERSION]. False for a file that does not exist or cannot be read.
     */
    fun upgrades(file: Path): Boolean = versionOf(file, utf8Only = true)?.let { it < CURRENT_VERSION } ?: false

    /** The files [anyOlder] reads in [folder] that pass [take]. */
    private fun collect(folder: Path, recursive: Boolean, take: (Path) -> Boolean): List<String> {
        if (!folder.isDirectory()) return emptyList()
        val files = mutableListOf<String>()
        collectInto(folder, "", recursive, take, files)
        return files.sorted()
    }

    private fun collectInto(
        folder: Path,
        prefix: String,
        recursive: Boolean,
        take: (Path) -> Boolean,
        into: MutableList<String>,
    ) {
        val entries = Files.list(folder).use { it.toList() }
        for (entry in entries) {
            when {
                entry.name.startsWith(".") -> Unit
                Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) ->
                    if (recursive) collectInto(entry, "$prefix${entry.name}/", true, take, into)
                entry.isRegularFile() && entry.name.endsWith(".yml", ignoreCase = true) ->
                    if (take(entry)) into += "$prefix${entry.name}"
            }
        }
    }

    /**
     * The layout version of the crate file [file], as [YamlFolder] reads it, or null when it cannot be read, is not
     * valid YAML, or with [utf8Only] is not saved as UTF-8. Without [utf8Only], a byte that is not UTF-8 is read as
     * U+FFFD.
     */
    private fun versionOf(file: Path, utf8Only: Boolean = false): Int? {
        val bytes = try {
            Files.readAllBytes(file)
        } catch (_: IOException) {
            return null
        }
        if (utf8Only && !isUtf8(bytes)) return null
        val yaml = YamlConfiguration()
        try {
            yaml.loadFromString(String(bytes, StandardCharsets.UTF_8))
        } catch (_: InvalidConfigurationException) {
            return null
        }
        return version(yaml.get(VERSION_KEY))
    }

    private fun isUtf8(bytes: ByteArray): Boolean =
        try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
            true
        } catch (_: CharacterCodingException) {
            false
        }

    /** The layout version [raw], the [VERSION_KEY] of a crate file, as [YamlFolder] reads it: 0 when it is not usable. */
    internal fun version(raw: Any?): Int = when (raw) {
        is Number -> raw.toInt()
        is String -> raw.trim().takeIf { VERSION_TEXT.matches(it) }?.toInt() ?: 0
        else -> 0
    }

    /** Whether [raw], the [VERSION_KEY] of a file, is a usable layout version of 0. */
    private fun writesVersionZero(raw: Any?): Boolean = when (raw) {
        is Number -> raw.toDouble() == 0.0
        is String -> raw.trim().let { VERSION_TEXT.matches(it) && it.toInt() == 0 }
        else -> false
    }

    /** An `amount` of a `type: currency` entry, with its setting such as `costs[0].amount`. */
    private class CurrencyAmount(val setting: String, val list: String, val index: Int, val raw: Any?)

    /** The amounts of the `type: currency` entries under `costs` and under `prizes.<id>.grants`, in that order. */
    private fun currencyAmounts(yaml: YamlConfiguration): List<CurrencyAmount> {
        val lists = mutableListOf("costs")
        yaml.getConfigurationSection("prizes")?.getKeys(false)?.forEach { lists += "prizes.$it.grants" }
        return lists.flatMap { list ->
            yaml.getList(list).orEmpty().mapIndexedNotNull { index, entry ->
                if (entry !is Map<*, *> || entry["type"]?.toString()?.lowercase() != "currency") return@mapIndexedNotNull null
                val raw = entry["amount"] ?: return@mapIndexedNotNull null
                CurrencyAmount("$list[$index].amount", list, index, raw)
            }
        }
    }

    private fun convertCurrencyAmounts(yaml: YamlConfiguration, decimals: Int, notes: (String) -> Unit) {
        currencyAmounts(yaml).groupBy { it.list }.forEach { (list, amounts) ->
            val entries = yaml.getList(list)?.toMutableList() ?: return@forEach
            amounts.forEach { amount ->
                val number = numberOf(amount.raw) ?: return@forEach
                val minor = number.toBigInteger()
                if (BigDecimal(minor).compareTo(number) != 0) {
                    notes(
                        "${amount.setting} is ${number.toPlainString()}, not a whole number of minor units; it is " +
                            "converted as Slate 0.6.0 read it, $minor, to " +
                            BigDecimal(minor).movePointLeft(decimals).stripTrailingZeros().toPlainString(),
                    )
                }
                val converted = yamlNumber(BigDecimal(minor).movePointLeft(decimals))
                entries[amount.index] = LinkedHashMap<Any?, Any?>(entries[amount.index] as Map<*, *>)
                    .apply { put("amount", converted) }
            }
            yaml.set(list, entries)
        }
    }

    /** [raw] as a number: a YAML number or text holding a decimal number, or null for anything else. */
    private fun numberOf(raw: Any?): BigDecimal? = when (raw) {
        is Int, is Long, is Short, is Byte, is BigInteger -> BigDecimal(raw.toString())
        is Double -> raw.takeIf { it.isFinite() }?.let { BigDecimal(it.toString()) }
        is Float -> raw.takeIf { it.isFinite() }?.let { BigDecimal(it.toString()) }
        is BigDecimal -> raw
        is String -> raw.trim().toBigDecimalOrNull()
        else -> null
    }

    /**
     * The error of a crate file whose currency amounts may be in either unit. Its message names [setting], and it
     * carries no stack trace.
     */
    private class UnknownAmountUnit(setting: String) : RuntimeException(
        "$setting is a currency amount and the file has no config-version, so Slate cannot tell which unit it is " +
            "in: write config-version: 0 if its amounts are in the minor units of Slate 0.6.0, to convert them, " +
            "or config-version: 1 if they are in the economy's money",
        null,
        false,
        false,
    )

    /**
     * [value] as the type YAML reads its text back as, so a crate file saved with it reads back as it is: a whole
     * number as an `Int` or a `Long`, a decimal number that a `double` holds exactly as a `double`, and any other as
     * its digits in text, which crate files also accept.
     */
    internal fun yamlNumber(value: BigDecimal): Any {
        val stripped = value.stripTrailingZeros()
        if (stripped.scale() <= 0) {
            val whole = stripped.toBigIntegerExact()
            return when {
                whole.bitLength() < Int.SIZE_BITS -> whole.toInt()
                whole.bitLength() < Long.SIZE_BITS -> whole.toLong()
                else -> whole.toString()
            }
        }
        val double = stripped.toDouble()
        return if (BigDecimal(double.toString()).compareTo(stripped) == 0) double else stripped.toPlainString()
    }
}
