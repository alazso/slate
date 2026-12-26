package so.alaz.slate.crate.anchor

import java.util.SortedSet
import java.util.TreeSet
import java.util.function.Supplier
import kotlinx.coroutines.future.await
import org.bukkit.Bukkit
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.ThreadTag

/**
 * Tells which worlds of anchors are missing on this server. A world is missing when it is not loaded and [folders]
 * finds no folder of it. A world that is not loaded and has a folder, such as one that Multiverse loads after Slate,
 * is not missing: its anchors are kept by world key and attach when it loads.
 */
class AnchorWorlds(
    private val dispatcher: Dispatcher,
    private val folders: WorldFolders,
) {
    /**
     * The keys of [worldKeys] whose world is missing, sorted. Reads the loaded worlds on the global region thread of
     * the dispatcher, and the file system on the calling thread, so call off the server threads.
     */
    suspend fun missing(worldKeys: Collection<String>): SortedSet<String> {
        val candidates = worldKeys.toSet()
        if (candidates.isEmpty()) return TreeSet()
        val unloaded = candidates - loadedWorldKeys(dispatcher)
        if (unloaded.isEmpty()) return TreeSet()
        return (unloaded - folders.withFolders(unloaded)).toSortedSet()
    }

    /**
     * Whether a folder of the world [worldKey] exists, so that the world counts as missing only while it is not
     * loaded and this is false. Reads the file system, so call off the server threads.
     */
    fun hasFolder(worldKey: String): Boolean = folders.exists(worldKey)

    /**
     * Logs the [missingLine] of [anchors], or nothing when no world of them is missing. Call off the server threads,
     * as [missing].
     */
    suspend fun logMissing(anchors: Collection<CrateAnchor>) {
        missingLine(anchors, missing(anchors.map { it.worldKey }))?.let(LogUtil::info)
    }

    companion object {
        /**
         * One line that counts the anchors of [anchors] in each world of [missing], or null when none of them is in
         * one.
         */
        fun missingLine(anchors: Collection<CrateAnchor>, missing: Set<String>): String? {
            val counts = anchors.filter { it.worldKey in missing }
                .groupingBy { it.worldKey }
                .eachCount()
                .toSortedMap()
            if (counts.isEmpty()) return null
            val worlds = counts.entries.joinToString(", ") { (world, count) -> "$world ($count)" }
            return "${counts.values.sum()} crate anchor(s) are in worlds that have no folder on this server: $worlds. " +
                "They stay stored for a server that shares the database, and their crates open and show their " +
                "holograms here once a world of that key loads"
        }
    }
}

/** The keys of the worlds loaded on this server, read on the global region thread of [dispatcher]. */
suspend fun loadedWorldKeys(dispatcher: Dispatcher): Set<String> =
    dispatcher.dispatch(
        ThreadTag.GLOBAL,
        Supplier { Bukkit.getWorlds().mapTo(HashSet()) { it.key.asString() } },
    ).await()
