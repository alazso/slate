package so.alaz.slate.display

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.TextDisplay
import org.bukkit.persistence.PersistentDataType
import org.bukkit.util.Transformation
import org.joml.Quaternionf
import org.joml.Vector3f
import so.alaz.slate.SlateKeys
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Scheduler

/**
 * Spawns, updates and removes the display entities of crate anchors. [renderLine] renders one hologram line the owner
 * wrote, for no viewer.
 */
class DisplayService(
    private val scheduler: Scheduler,
    private val crateManager: CrateManager,
    private val anchorService: AnchorService,
    private val factory: DisplayFactory,
    private val pluginScope: CoroutineScope,
    private val renderLine: (String) -> Component,
) {
    private val groups = ConcurrentHashMap<UUID, DisplayGroup>()
    private val anchorDisplayGroups = ConcurrentHashMap<AnchorDisplayKey, UUID>()
    private val displayEntitiesAvailable = displayClassAvailable("org.bukkit.entity.TextDisplay") &&
        displayClassAvailable("org.bukkit.entity.ItemDisplay")

    /**
     * Registers a display group for [spec] and spawns its entities on the region thread owning its base location.
     * Returns null, registering nothing, when display entities are unavailable, the world of the base location is not
     * loaded or the spawn task is not scheduled. A group that is removed or detached before its spawn task runs spawns
     * nothing, and the entities of a spawn that fails part way are removed with the group.
     */
    fun createDisplayGroup(spec: DisplayGroupSpec): DisplayGroup? {
        if (!displayEntitiesAvailable) {
            LogUtil.warn("Display entities are unavailable on this server; crate displays are disabled.")
            return null
        }
        if (spec.baseLocation.world == null) {
            LogUtil.warn("Skipping display for ${spec.ownerType}:${spec.ownerId}; world is not loaded.")
            return null
        }

        val group = DisplayGroup(
            id = UUID.randomUUID(),
            ownerType = spec.ownerType,
            ownerId = spec.ownerId,
            baseLocation = spec.baseLocation,
            removeHandler = ::removeDisplayGroup,
            teleportHandler = ::teleportDisplayGroup,
            textUpdateHandler = ::updateDisplayGroupLines,
        )
        groups[group.id] = group

        val scheduled = runAt(spec.baseLocation) {
            if (groups[group.id] !== group) return@runAt
            val spawned = mutableListOf<Entity>()
            runCatching {
                val world = spec.baseLocation.loadedWorld()
                if (world == null) {
                    groups.remove(group.id)
                    LogUtil.debug("Skipping display for ${spec.ownerType}:${spec.ownerId}; world is not loaded.")
                    return@runCatching
                }
                if (!world.isChunkLoaded(spec.baseLocation.blockX shr 4, spec.baseLocation.blockZ shr 4)) {
                    groups.remove(group.id)
                    LogUtil.debug("Skipping display for ${spec.ownerType}:${spec.ownerId}; chunk is not loaded.")
                    return@runCatching
                }
                spec.elements.forEach { element -> spawnElement(group, spec.baseLocation, element)?.let(spawned::add) }
                group.setEntityUuids(spawned.map { it.uniqueId })
            }.onFailure { error ->
                groups.remove(group.id)
                spawned.forEach { entity -> runCatching { entity.remove() } }
                LogUtil.error("display.spawn", "Failed to spawn display for ${spec.ownerType}:${spec.ownerId}", error)
            }
        }
        if (!scheduled) {
            groups.remove(group.id)
            return null
        }
        return group
    }

    fun updateDisplayGroup(spec: DisplayGroupSpec): DisplayGroup? {
        removeDisplayGroups(spec.ownerType, spec.ownerId)
        return createDisplayGroup(spec)
    }

    fun removeDisplayGroup(groupId: UUID) {
        val group = groups.remove(groupId) ?: return
        anchorKeyForGroup(group)?.let { anchorDisplayGroups.remove(it, group.id) }
        runAt(group.baseLocation) {
            group.entityUuids.forEach { entityId ->
                val entity = Bukkit.getEntity(entityId)
                if (entity != null && isOwnedDisplay(entity)) {
                    entity.remove()
                }
            }
            removeNearbyOwnedDisplays(group.baseLocation, OWNED_DISPLAY_RADIUS, groupId = group.id)
        }
    }

    fun removeDisplayGroups(ownerType: String, ownerId: String) {
        groups.values
            .filter { it.ownerType == ownerType && it.ownerId == ownerId }
            .map { it.id }
            .forEach(::removeDisplayGroup)
    }

    fun removeDisplayGroupAt(ownerType: String, ownerId: String, location: Location) {
        groups.values
            .filter { it.ownerType == ownerType && it.ownerId == ownerId && it.baseLocation.sameBlock(location) }
            .map { it.id }
            .forEach(::removeDisplayGroup)
        cleanupStaleDisplaysNear(location, OWNED_DISPLAY_RADIUS, ownerType, ownerId)
    }

    /**
     * Removes the displays of the crate [crateId]: every display group it owns, and each display Slate drew for it near
     * one of [anchors], on the region thread owning that anchor's block. The worlds of [anchors] are looked up on the
     * global region thread, and an anchor whose world is not loaded is skipped.
     */
    fun removeCrateDisplays(crateId: String, anchors: Collection<CrateAnchor>) {
        removeDisplayGroups(CRATE_OWNER, crateId)
        if (anchors.isEmpty()) return
        scheduler.global {
            anchors.forEach { anchor ->
                val world = NamespacedKey.fromString(anchor.worldKey)?.let(Bukkit::getWorld) ?: return@forEach
                val center = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
                runAt(center) {
                    removeNearbyOwnedDisplays(center, OWNED_DISPLAY_RADIUS, CRATE_OWNER, crateId)
                }
            }
        }
    }

    /**
     * Removes the hologram of [anchor], whose stored row is removed, as the removal of the anchor at a block does: the
     * display group of its crate at its block and each display Slate drew for that crate near the block are removed on
     * the region thread owning the block, then the displays are drawn again through [reloadDisplays]. The world of
     * [anchor] is looked up on the global region thread, and nothing is done when it is not loaded.
     */
    fun removeAnchorDisplay(anchor: CrateAnchor) {
        scheduler.global {
            val world = NamespacedKey.fromString(anchor.worldKey)?.let(Bukkit::getWorld) ?: return@global
            removeDisplayGroupAt(CRATE_OWNER, anchor.crateId, Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5))
            reloadDisplays()
        }
    }

    fun removeAllOwnedDisplays() {
        groups.keys.toList().forEach(::removeDisplayGroup)
        anchorDisplayGroups.clear()
        cleanupAllStaleDisplays()
    }

    fun removeAllOwnedDisplaysImmediate() {
        groups.keys.toList().forEach(::removeDisplayGroupImmediate)
        anchorDisplayGroups.clear()
        cleanupAllStaleDisplaysImmediate()
    }

    fun reloadDisplays() {
        removeAllOwnedDisplays()
        reconcileAllAnchors()
    }

    fun reconcileAllAnchors() {
        reconcileAnchors { true }
    }

    fun reconcileWorld(world: World) {
        val worldKey = world.key.asString()
        reconcileAnchors { it.worldKey == worldKey }
    }

    fun reconcileChunk(
        world: World,
        chunkX: Int,
        chunkZ: Int,
    ) {
        val worldKey = world.key.asString()
        reconcileAnchors { anchor ->
            anchor.worldKey == worldKey && (anchor.x shr 4) == chunkX && (anchor.z shr 4) == chunkZ
        }
    }

    /**
     * Forgets every display group drawn in [world] and the anchor displays that map to them, so the display of each
     * anchor is drawn once when a world of its key loads again. Call when [world] unloads, on the thread that unloads
     * it, which on Paper owns every region of it. Display entities are not persistent, so the unload discards them
     * with the world. A group whose world is no longer loaded is forgotten with them.
     */
    fun detachWorld(world: World) {
        val worldKey = world.key.asString()
        val worldId = world.uid
        groups.values.removeIf { group ->
            val groupWorld = group.baseLocation.loadedWorld()
            groupWorld == null || groupWorld.uid == worldId
        }
        anchorDisplayGroups.keys.removeIf { it.worldKey == worldKey }
    }

    /**
     * Ensures the display of every anchor [filter] accepts, each on the region thread owning its block. An anchor whose
     * world is not loaded, or unloads before the task of its block runs, is skipped.
     *
     * The region tasks are queued from a task on the global region thread. That queue runs in order, so they are queued
     * after the chunk tasks of a [cleanupAllStaleDisplays] called before this, which would otherwise remove the displays
     * they spawn on Folia.
     */
    private fun reconcileAnchors(filter: (CrateAnchor) -> Boolean) {
        pluginScope.launch {
            val anchors = runCatching { anchorService.allAnchors().filter(filter) }
                .onFailure {
                    if (it !is CancellationException) {
                        LogUtil.error("display.reconcile", "Failed to read crate anchors", it)
                    }
                }
                .getOrNull() ?: return@launch
            scheduler.global {
                anchors.forEach { anchor ->
                    val world = NamespacedKey.fromString(anchor.worldKey)?.let(Bukkit::getWorld) ?: return@forEach
                    val block = Location(world, anchor.x.toDouble(), anchor.y.toDouble(), anchor.z.toDouble())
                    runAt(block) {
                        if (!block.isWorldLoaded) return@runAt
                        runCatching { ensureAnchorDisplay(world, anchor) }.onFailure {
                            LogUtil.error("display.reconcile", "Failed to reconcile the display of crate ${anchor.crateId}", it)
                        }
                    }
                }
            }
        }
    }

    fun cleanupStaleDisplaysNear(
        location: Location,
        radius: Double,
        ownerType: String? = null,
        ownerId: String? = null,
    ) {
        if (location.world == null) return
        runAt(location) {
            removeNearbyOwnedDisplays(location, radius, ownerType, ownerId)
        }
    }

    fun cleanupAllStaleDisplays() {
        scheduler.global {
            Bukkit.getWorlds().forEach { world ->
                world.loadedChunks.forEach { chunk ->
                    val location = Location(world, chunk.x * 16.0 + 8.0, world.minHeight.toDouble(), chunk.z * 16.0 + 8.0)
                    runAt(location) {
                        chunk.entities
                            .filter { isOwnedDisplay(it) }
                            .forEach { it.remove() }
                    }
                }
            }
        }
    }

    fun cleanupAllStaleDisplaysImmediate() {
        Bukkit.getWorlds().forEach { world ->
            world.loadedChunks.forEach { chunk ->
                chunk.entities
                    .filter { isOwnedDisplay(it) }
                    .forEach { it.remove() }
            }
        }
    }

    private fun teleportDisplayGroup(groupId: UUID, location: Location) {
        val group = groups[groupId] ?: return
        runAt(group.baseLocation) {
            group.entityUuids.forEach { entityId ->
                val entity = Bukkit.getEntity(entityId) ?: return@forEach
                if (isOwnedDisplay(entity)) {
                    entity.teleport(location)
                }
            }
        }
    }

    private fun removeDisplayGroupImmediate(groupId: UUID) {
        val group = groups.remove(groupId) ?: return
        anchorKeyForGroup(group)?.let { anchorDisplayGroups.remove(it, group.id) }
        group.entityUuids.forEach { entityId ->
            val entity = Bukkit.getEntity(entityId)
            if (entity != null && isOwnedDisplay(entity)) {
                entity.remove()
            }
        }
        removeNearbyOwnedDisplays(group.baseLocation, OWNED_DISPLAY_RADIUS, groupId = group.id)
    }

    private fun updateDisplayGroupLines(groupId: UUID, lines: List<String>) {
        val group = groups[groupId] ?: return
        runAt(group.baseLocation) {
            var lineIndex = 0
            group.entityUuids.forEach { entityId ->
                val entity = Bukkit.getEntity(entityId) ?: return@forEach
                if (entity is TextDisplay && isOwnedDisplay(entity) && lineIndex < lines.size) {
                    entity.text(renderLine(lines[lineIndex]))
                    lineIndex++
                }
            }
        }
    }

    private fun spawnElement(group: DisplayGroup, baseLocation: Location, spec: DisplayElementSpec): Entity? {
        val world = baseLocation.world ?: return null
        val location = baseLocation.clone().add(spec.offset)
        return when (spec.type) {
            DisplayElementType.TEXT -> world.spawn(location, TextDisplay::class.java) { entity ->
                configureDisplay(entity, group, spec, "text")
                entity.text(spec.text?.let(renderLine) ?: Component.empty())
                entity.alignment = spec.alignment
                entity.isShadowed = spec.shadowed
                entity.isSeeThrough = spec.seeThrough
                spec.backgroundColor?.let { entity.backgroundColor = it }
            }

            DisplayElementType.ITEM -> world.spawn(location, ItemDisplay::class.java) { entity ->
                configureDisplay(entity, group, spec, "item")
                spec.itemStack?.let { entity.setItemStack(it.clone()) }
                entity.itemDisplayTransform = spec.itemTransform
            }
        }
    }

    private fun configureDisplay(entity: Display, group: DisplayGroup, spec: DisplayElementSpec, elementType: String) {
        entity.isPersistent = false
        entity.customName(null)
        entity.isCustomNameVisible = false
        entity.billboard = spec.billboard
        entity.viewRange = spec.viewRange
        entity.transformation = Transformation(
            Vector3f(),
            Quaternionf(),
            Vector3f(spec.scale, spec.scale, spec.scale),
            Quaternionf(),
        )
        entity.persistentDataContainer.set(SlateKeys.DISPLAY_OWNED, PersistentDataType.BYTE, 1)
        entity.persistentDataContainer.set(SlateKeys.DISPLAY_GROUP_ID, PersistentDataType.STRING, group.id.toString())
        entity.persistentDataContainer.set(SlateKeys.DISPLAY_OWNER_TYPE, PersistentDataType.STRING, group.ownerType)
        entity.persistentDataContainer.set(SlateKeys.DISPLAY_OWNER_ID, PersistentDataType.STRING, group.ownerId)
        entity.persistentDataContainer.set(SlateKeys.DISPLAY_ELEMENT_TYPE, PersistentDataType.STRING, elementType)
        entity.addScoreboardTag("slate_display")
        entity.addScoreboardTag("slate_${group.ownerType}_display")
    }

    /**
     * Whether [entity] is a display Slate drew, of the owner [ownerType] and [ownerId] and in the group [groupId] when
     * each is given.
     */
    private fun isOwnedDisplay(
        entity: Entity,
        ownerType: String? = null,
        ownerId: String? = null,
        groupId: UUID? = null,
    ): Boolean {
        val container = entity.persistentDataContainer
        val owned = container.has(SlateKeys.DISPLAY_OWNED, PersistentDataType.BYTE) ||
            entity.scoreboardTags.contains("slate_display")
        if (!owned) return false
        if (ownerType != null && container.get(SlateKeys.DISPLAY_OWNER_TYPE, PersistentDataType.STRING) != ownerType) return false
        if (ownerId != null && container.get(SlateKeys.DISPLAY_OWNER_ID, PersistentDataType.STRING) != ownerId) return false
        if (groupId != null && container.get(SlateKeys.DISPLAY_GROUP_ID, PersistentDataType.STRING) != groupId.toString()) return false
        return true
    }

    private fun removeNearbyOwnedDisplays(
        location: Location,
        radius: Double,
        ownerType: String? = null,
        ownerId: String? = null,
        groupId: UUID? = null,
    ) {
        val world = location.loadedWorld() ?: return
        world.getNearbyEntities(location, radius, radius, radius)
            .filter { isOwnedDisplay(it, ownerType, ownerId, groupId) }
            .forEach { it.remove() }
    }

    /**
     * Runs [task] on the region thread owning [location], or drops it when the world of [location] is not loaded.
     * Returns whether the task was scheduled.
     */
    private fun runAt(location: Location, task: () -> Unit): Boolean =
        location.isWorldLoaded && scheduler.region(location, task) != null

    /** The world of this location while it is loaded, or null. */
    private fun Location.loadedWorld(): World? = if (isWorldLoaded) world else null

    private fun Location.sameBlock(other: Location): Boolean {
        val worldId = loadedWorld()?.uid ?: return false
        return worldId == other.loadedWorld()?.uid &&
            blockX == other.blockX &&
            blockY == other.blockY &&
            blockZ == other.blockZ
    }

    /** Spawns the display of [anchor] in [world] unless it is alive. Runs on the region thread owning the anchor's block. */
    private fun ensureAnchorDisplay(world: World, anchor: CrateAnchor) {
        val chunkX = anchor.x shr 4
        val chunkZ = anchor.z shr 4
        if (!world.isChunkLoaded(chunkX, chunkZ)) return

        val key = AnchorDisplayKey(anchor.crateId, anchor.worldKey, anchor.x, anchor.y, anchor.z)
        val existingGroupId = anchorDisplayGroups[key]
        if (existingGroupId != null) {
            val existingGroup = groups[existingGroupId]
            if (existingGroup != null && isGroupAlive(existingGroup)) {
                return
            }
            anchorDisplayGroups.remove(key, existingGroupId)
            if (existingGroup != null) {
                removeDisplayGroup(existingGroupId)
            }
        }

        val crate = crateManager.byId(anchor.crateId) ?: return
        val base = Location(world, anchor.x + 0.5, anchor.y + 0.5, anchor.z + 0.5)
        val spec = factory.crateDisplay(crate, base) ?: return
        val group = createDisplayGroup(spec) ?: return
        anchorDisplayGroups[key] = group.id
    }

    private fun isGroupAlive(group: DisplayGroup): Boolean =
        group.entityUuids
            .mapNotNull(Bukkit::getEntity)
            .any(::isOwnedDisplay)

    private fun anchorKeyForGroup(group: DisplayGroup): AnchorDisplayKey? {
        if (group.ownerType != CRATE_OWNER) return null
        val worldKey = group.baseLocation.loadedWorld()?.key?.asString() ?: return null
        return AnchorDisplayKey(
            crateId = group.ownerId,
            worldKey = worldKey,
            x = group.baseLocation.blockX,
            y = group.baseLocation.blockY,
            z = group.baseLocation.blockZ,
        )
    }

    private fun displayClassAvailable(className: String): Boolean = runCatching {
        Class.forName(className)
    }.isSuccess

    private data class AnchorDisplayKey(
        val crateId: String,
        val worldKey: String,
        val x: Int,
        val y: Int,
        val z: Int,
    )

    private companion object {
        /** The owner type of the displays of a crate anchor. */
        const val CRATE_OWNER = "crate"

        /** How far from the base location of a display group, or the center of an anchor's block, its displays are looked for. */
        const val OWNED_DISPLAY_RADIUS = 4.0
    }
}
