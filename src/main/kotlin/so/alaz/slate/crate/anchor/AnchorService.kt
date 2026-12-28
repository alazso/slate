package so.alaz.slate.crate.anchor

import org.bukkit.Location
import org.bukkit.World
import so.alaz.slate.storage.StorageService
import java.util.concurrent.ConcurrentHashMap

class AnchorService(
    private val storageService: StorageService,
) {
    private val anchorCache = ConcurrentHashMap<AnchorKey, String>()

    /**
     * Replaces the cached anchors with those in storage. The stored anchors are added before the others are removed,
     * so a stored anchor is cached at every moment of the rebuild for the threads that read the cache meanwhile.
     */
    suspend fun warmCache() {
        val stored = storageService.listCrateAnchors().associate { anchor ->
            AnchorKey(anchor.worldKey, anchor.x, anchor.y, anchor.z) to anchor.crateId
        }
        anchorCache.putAll(stored)
        anchorCache.keys.retainAll(stored.keys)
    }

    /**
     * Replaces the cached anchors in the world of the key [worldKey] with those stored in it, as [warmCache] replaces
     * every cached anchor, so an anchor that a server sharing the database stored there is cached once the world
     * loads on this server.
     */
    suspend fun warmWorld(worldKey: String) {
        val stored = storageService.listCrateAnchors()
            .filter { it.worldKey == worldKey }
            .associate { anchor -> AnchorKey(anchor.worldKey, anchor.x, anchor.y, anchor.z) to anchor.crateId }
        anchorCache.putAll(stored)
        anchorCache.keys.removeIf { it.worldKey == worldKey && it !in stored }
    }

    suspend fun addOrReplaceAnchor(crateId: String, location: Location) {
        val world = requireNotNull(location.world) { "Anchor location world is null" }
        storageService.upsertCrateAnchor(
            crateId = crateId,
            worldKey = world.key.asString(),
            x = location.blockX,
            y = location.blockY,
            z = location.blockZ,
        )
        anchorCache[AnchorKey(world.key.asString(), location.blockX, location.blockY, location.blockZ)] = crateId
    }

    suspend fun removeAnchor(location: Location): Boolean {
        val world = requireNotNull(location.world) { "Anchor location world is null" }
        return removeAnchor(world.key.asString(), location.blockX, location.blockY, location.blockZ)
    }

    /**
     * Removes the anchor at the block [x], [y], [z] of the world of the key [worldKey] from storage, and from the
     * cache when storage had it, whether that world is loaded, not loaded, or missing on this server. Gives whether
     * storage had it.
     */
    suspend fun removeAnchor(worldKey: String, x: Int, y: Int, z: Int): Boolean {
        val removed = storageService.removeCrateAnchor(worldKey = worldKey, x = x, y = y, z = z)
        if (removed) anchorCache.remove(AnchorKey(worldKey, x, y, z))
        return removed
    }

    /**
     * Removes every anchor of the crate [crateId] in a world whose key is in [worldKeys] from storage, then every
     * cached anchor of [crateId] in those worlds, and gives the anchors of [crateId] removed from storage and those
     * kept there in other worlds.
     */
    suspend fun removeAnchors(crateId: String, worldKeys: Set<String>): CrateAnchorRemoval {
        val removal = storageService.removeCrateAnchors(crateId, worldKeys)
        anchorCache.entries.removeIf { (key, id) -> id == crateId && key.worldKey in worldKeys }
        return removal
    }

    fun crateIdAtCached(location: Location): String? {
        val world = requireNotNull(location.world) { "Anchor location world is null" }
        return crateIdAtCached(world, location.blockX, location.blockY, location.blockZ)
    }

    /** The crate of the cached anchor at the block [x], [y], [z] of [world], or null. Safe from any thread. */
    fun crateIdAtCached(world: World, x: Int, y: Int, z: Int): String? {
        if (anchorCache.isEmpty()) return null
        return anchorCache[AnchorKey(world.key.asString(), x, y, z)]
    }

    suspend fun crateIdAt(location: Location): String? {
        val world = requireNotNull(location.world) { "Anchor location world is null" }
        return storageService.getCrateAnchor(
            worldKey = world.key.asString(),
            x = location.blockX,
            y = location.blockY,
            z = location.blockZ,
        )?.crateId
    }

    suspend fun allAnchors(): List<CrateAnchor> = storageService.listCrateAnchors()

    private data class AnchorKey(
        val worldKey: String,
        val x: Int,
        val y: Int,
        val z: Int,
    )
}
