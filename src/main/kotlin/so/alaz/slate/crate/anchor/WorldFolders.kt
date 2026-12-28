package so.alaz.slate.crate.anchor

import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.isDirectory
import org.bukkit.NamespacedKey

/**
 * Finds the folder of a world on disk by the key of the world, under the world container [container] that holds the
 * level directory [levelDirectory], the folder of the main world.
 *
 * A world of the key `<namespace>:<path>` has a folder when one of these is a directory:
 *  - `<level directory>/dimensions/<namespace>/<path>`, where Paper keeps every world from 26.1 on;
 *  - a folder of the container whose world has that key by the name Paper gives a world it loads by name, and that
 *    Paper moves into the level directory when the world first loads: the level directory for `minecraft:overworld`,
 *    `<level name>_nether` for `minecraft:the_nether`, `<level name>_the_end` for `minecraft:the_end`, and any other
 *    folder for the `minecraft` key whose path is the folder's name in lower case with each space as `_`;
 *  - `<namespace>_<path>` of the container, for a key of a namespace other than `minecraft`.
 *
 * A key that does not parse as a [NamespacedKey] has no folder, and neither has a path that leads out of the
 * container. When the container cannot be listed, every key that parses counts as having a folder, so an error never
 * makes a world count as missing.
 */
class WorldFolders(container: Path, levelDirectory: Path) {
    private val container: Path = container.toAbsolutePath().normalize()
    private val levelDirectory: Path = levelDirectory.toAbsolutePath().normalize()
    private val levelName: String = this.levelDirectory.fileName?.toString().orEmpty()

    /** Whether a folder of the world [worldKey] exists. Reads the file system, so call off the server threads. */
    fun exists(worldKey: String): Boolean = worldKey in withFolders(listOf(worldKey))

    /**
     * The keys of [worldKeys] whose world has a folder. Lists the container at most once. Reads the file system, so
     * call off the server threads.
     */
    fun withFolders(worldKeys: Collection<String>): Set<String> {
        val namedFolderKeys by lazy(LazyThreadSafetyMode.NONE) { namedFolderKeys() }
        return worldKeys.filterTo(HashSet()) { worldKey ->
            val key = NamespacedKey.fromString(worldKey) ?: return@filterTo false
            folders(key).any { it.isDirectory() } || namedFolderKeys?.contains(key.asString()) ?: true
        }
    }

    private fun folders(key: NamespacedKey): List<Path> = buildList {
        add(levelDirectory.resolve(DIMENSIONS).resolve(key.namespace).resolve(key.key))
        if (key.namespace != NamespacedKey.MINECRAFT) add(container.resolve("${key.namespace}_${key.key}"))
    }.filter { it.normalize().startsWith(container) }

    /**
     * The key of the world of each folder of the container, as Paper keys the world it loads by the folder's name, or
     * null when the container cannot be listed. A folder whose name gives no valid key is left out.
     */
    private fun namedFolderKeys(): Set<String>? {
        if (!container.isDirectory()) return emptySet()
        return try {
            Files.list(container).use { entries ->
                entries.filter { it.isDirectory() }
                    .map { "${NamespacedKey.MINECRAFT}:${keyPath(it.fileName.toString())}" }
                    .filter { NamespacedKey.fromString(it) != null }
                    .toList()
                    .toSet()
            }
        } catch (_: IOException) {
            null
        } catch (_: UncheckedIOException) {
            null
        }
    }

    private fun keyPath(folderName: String): String = when (folderName) {
        levelName -> OVERWORLD
        "${levelName}_nether" -> THE_NETHER
        "${levelName}_the_end" -> THE_END
        else -> folderName.lowercase(Locale.ENGLISH).replace(" ", "_")
    }

    private companion object {
        const val DIMENSIONS = "dimensions"
        const val OVERWORLD = "overworld"
        const val THE_NETHER = "the_nether"
        const val THE_END = "the_end"
    }
}
