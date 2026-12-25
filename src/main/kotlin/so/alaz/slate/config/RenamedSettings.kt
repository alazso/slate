package so.alaz.slate.config

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import so.alaz.taffy.config.ConfigUpgrade

/**
 * A setting a file wrote under [old], a name other than its current one, read as [new]. [both] is set when the file
 * also set [new].
 */
data class RenamedSetting(val old: String, val new: String, val both: BothNames? = null) {
    /**
     * The values a file held under both names of a setting, each as text: [kept] is the value under the new name
     * afterwards, the one from the old name when [oldKept], and [dropped] is the other.
     */
    data class BothNames(val oldKept: Boolean, val kept: String, val dropped: String)

    /** What happened to the setting, as one clause for a log line. */
    fun describe(): String = when {
        both == null -> "$old is the old name of $new and is read as $new; rename it to $new"
        both.oldKept ->
            "$old is the old name of $new, which is also set, so $old (${both.kept}) is read as $new and " +
                "$new (${both.dropped}) is ignored; remove $new and rename $old to $new"
        else -> "$old is the old name of $new, which is also set, so $old is ignored; remove $old"
    }

    /** The rename, as one item of a list in a log line. */
    fun listed(): String = when {
        both == null -> "$old to $new"
        both.oldKept -> "$old to $new, with its value ${both.kept} in place of the ${both.dropped} under $new"
        else -> "$old dropped with its value ${both.dropped}, as $new is also set, to ${both.kept}"
    }
}

/** Moves settings under old names to their new names in a parsed file. */
object RenamedSettings {
    /**
     * Moves the value or the section at [from] to [to] in [yaml], with the comments above and beside each key, as
     * [ConfigUpgrade.Keys.move] does in an upgrade step: what [yaml] already holds at [to] wins, a key is dropped where
     * a path above its new place holds a plain value, and [from] is gone afterwards. Nothing changes when [yaml] has
     * no key at [from] or both paths are the same.
     *
     * @return whether [yaml] held a key at [from] that is no longer there
     */
    fun move(yaml: YamlConfiguration, from: String, to: String): Boolean {
        if (from == to || !yaml.contains(from, true)) return false
        val moved = mutableListOf(moved(yaml, from, to))
        yaml.getConfigurationSection(from)?.getKeys(true)?.forEach { key ->
            moved += moved(yaml, "$from.$key", "$to.$key")
        }
        yaml.set(from, null)
        for (key in moved) {
            if (yaml.contains(key.to, true) || underValue(yaml, key.to)) continue
            if (key.value == null) yaml.createSection(key.to) else yaml.set(key.to, key.value)
            yaml.setComments(key.to, key.comments)
            yaml.setInlineComments(key.to, key.inlineComments)
        }
        return true
    }

    /**
     * Moves each of [renames], an old path with its new one, through [move], and gives a [RenamedSetting] for each old
     * path the file held, in the order of [renames]. When [yaml] holds a key at both paths, the value at the new path
     * is kept, as [move] keeps it, unless [remove] is given: [remove] then removes the key at the new path before the
     * move, and the value at the old path is kept.
     */
    fun moveAll(
        yaml: YamlConfiguration,
        renames: List<Pair<String, String>>,
        move: (String, String) -> Boolean,
        remove: ((String) -> Boolean)? = null,
    ): List<RenamedSetting> =
        renames.mapNotNull { (from, to) ->
            if (from == to || !yaml.contains(from, true)) return@mapNotNull null
            val both = if (yaml.contains(to, true)) {
                val old = shown(yaml, from)
                val new = shown(yaml, to)
                if (remove != null) {
                    remove(to)
                    RenamedSetting.BothNames(oldKept = true, kept = old, dropped = new)
                } else {
                    RenamedSetting.BothNames(oldKept = false, kept = new, dropped = old)
                }
            } else {
                null
            }
            if (move(from, to)) RenamedSetting(from, to, both) else null
        }

    /**
     * The line an upgrade step gives for [renamed], the settings it moved through [moveAll] with a remove function,
     * after the name of the file.
     */
    fun upgradeNote(renamed: List<RenamedSetting>): String {
        val line = "has settings under old names, which are renamed to kebab-case: ${renamed.joinToString { it.listed() }}"
        if (renamed.none { it.both != null }) return line
        return "$line. Where a setting was set under both names, the value under the old name, which the previous " +
            "version of Slate read, is kept"
    }

    /** The value at [path] in [yaml] as text for a log line. */
    private fun shown(yaml: YamlConfiguration, path: String): String = shown(yaml.get(path))

    /** [value], a value of a parsed file, as text for a log line: `a section` for a section or a map. */
    fun shown(value: Any?): String = when (value) {
        is ConfigurationSection, is Map<*, *> -> "a section"
        else -> value.toString()
    }

    /** One key on its way to [to]; a null [value] stands for a section. */
    private class Moved(val to: String, val value: Any?, val comments: List<String?>, val inlineComments: List<String?>)

    private fun moved(yaml: YamlConfiguration, from: String, to: String): Moved =
        Moved(
            to,
            if (yaml.isConfigurationSection(from)) null else yaml.get(from),
            yaml.getComments(from),
            yaml.getInlineComments(from),
        )

    /** Whether a path above [path] holds a value that is not a section. */
    private fun underValue(yaml: YamlConfiguration, path: String): Boolean {
        var end = path.indexOf('.')
        while (end > 0) {
            val parent = path.substring(0, end)
            if (yaml.contains(parent, true) && !yaml.isConfigurationSection(parent)) return true
            end = path.indexOf('.', end + 1)
        }
        return false
    }
}
