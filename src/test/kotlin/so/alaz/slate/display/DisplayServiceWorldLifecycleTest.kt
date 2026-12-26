package so.alaz.slate.display

import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkAll
import java.util.UUID
import java.util.function.Consumer
import java.util.logging.Logger
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.entity.Entity
import org.bukkit.entity.TextDisplay
import org.bukkit.event.world.ChunkLoadEvent
import org.bukkit.event.world.WorldLoadEvent
import org.bukkit.event.world.WorldUnloadEvent
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.util.Vector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.SlateKeys
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.listener.AnchorWorldListener
import so.alaz.slate.listener.DisplayLifecycleListener
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.test.CapturedLog

/**
 * Loads, unloads and loads again a world that a plugin such as Multiverse loads after Slate, through the world and
 * chunk events, on a fake server: one thread that runs the global and region tasks in the order they are queued, and
 * display entities that live until they are removed or their world unloads, as entities that are not persistent do.
 */
class DisplayServiceWorldLifecycleTest {
    private val arenaKey = NamespacedKey.minecraft("arena")
    private val lobbyKey = NamespacedKey.minecraft("lobby")
    private val ownedKey = NamespacedKey("slatetest", "display_owned")
    private val groupKey = NamespacedKey("slatetest", "display_group_id")
    private val ownerTypeKey = NamespacedKey("slatetest", "display_owner_type")
    private val ownerIdKey = NamespacedKey("slatetest", "display_owner_id")
    private val elementKey = NamespacedKey("slatetest", "display_element_type")

    /** Two anchors two blocks apart, on each side of the border of chunks 0 and 1. */
    private var anchors = listOf(
        CrateAnchor(crateId = "alpha", worldKey = arenaKey.asString(), x = 15, y = 64, z = 0),
        CrateAnchor(crateId = "beta", worldKey = arenaKey.asString(), x = 17, y = 64, z = 0),
    )

    private val scheduler = mockk<Scheduler>()
    private val crateManager = mockk<CrateManager>()
    private val anchorService = mockk<AnchorService>()
    private val factory = mockk<DisplayFactory>()
    private val serverThread = ArrayDeque<Runnable>()
    private val entities = LinkedHashMap<UUID, LiveDisplay>()
    private val loadedWorlds = LinkedHashMap<NamespacedKey, World>()
    private val log = CapturedLog()
    private val reported = mutableListOf<String>()

    private class LiveDisplay(val entity: Entity, val world: World, val location: Location, val data: Map<NamespacedKey, Any>)

    @BeforeEach
    fun setUp() {
        LogUtil.init(log.logger, ErrorReports().apply { install { source, _ -> reported += source } })
        mockkObject(SlateKeys)
        every { SlateKeys.DISPLAY_OWNED } returns ownedKey
        every { SlateKeys.DISPLAY_GROUP_ID } returns groupKey
        every { SlateKeys.DISPLAY_OWNER_TYPE } returns ownerTypeKey
        every { SlateKeys.DISPLAY_OWNER_ID } returns ownerIdKey
        every { SlateKeys.DISPLAY_ELEMENT_TYPE } returns elementKey
        mockkStatic(Bukkit::class)
        every { Bukkit.getWorld(any<NamespacedKey>()) } answers { loadedWorlds[firstArg()] }
        every { Bukkit.getWorld(any<UUID>()) } answers { loadedWorlds.values.firstOrNull { it.uid == firstArg<UUID>() } }
        every { Bukkit.getEntity(any()) } answers { entities[firstArg()]?.entity }
        every { Bukkit.getWorlds() } answers { loadedWorlds.values.toList() }
        every { scheduler.region(any(), any()) } answers {
            serverThread.addLast(secondArg())
            mockk(relaxed = true)
        }
        every { scheduler.global(any()) } answers {
            serverThread.addLast(firstArg())
            true
        }
        coEvery { anchorService.allAnchors() } answers { anchors }
        coEvery { anchorService.warmWorld(any()) } just runs
        every { crateManager.byId(any()) } answers {
            val crate = mockk<CrateDefinition>()
            every { crate.id } returns firstArg()
            crate
        }
        every { factory.crateDisplay(any(), any()) } answers {
            DisplayGroupSpec(
                ownerType = "crate",
                ownerId = firstArg<CrateDefinition>().id,
                baseLocation = secondArg(),
                elements = listOf(DisplayElementSpec(type = DisplayElementType.TEXT, offset = Vector(0.0, 0.5, 0.0), text = "Crate")),
            )
        }
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @Test
    fun `a world loaded after Slate shows one hologram per anchor`() = runTest {
        val service = service(this)
        service.reconcileAllAnchors()
        runServer()
        assertEquals(emptyMap<String, Int>(), holograms())

        val arena = loadWorld(service)
        runServer()

        assertEquals(mapOf("alpha" to 1, "beta" to 1), holograms(arena))
        assertEquals(entities.size, holograms(arena).values.sum())
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a world that unloads and loads again shows one hologram per anchor`() = runTest {
        val service = service(this)
        val first = loadWorld(service)
        runServer()
        assertEquals(mapOf("alpha" to 1, "beta" to 1), holograms(first))

        unloadWorld(service, first)
        runServer()
        assertEquals(emptyMap<String, Int>(), holograms())

        val second = loadWorld(service)
        runServer()

        assertEquals(mapOf("alpha" to 1, "beta" to 1), holograms(second))
        assertEquals(2, entities.size)
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a reload after a world unloaded and loaded again keeps one hologram per anchor`() = runTest {
        val service = service(this)
        unloadWorld(service, loadWorld(service).also { runServer() })
        val second = loadWorld(service)
        runServer()

        service.reloadDisplays()
        runServer()

        assertEquals(mapOf("alpha" to 1, "beta" to 1), holograms(second))
        assertEquals(2, entities.size)
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a world that unloads leaves the displays of the other worlds in place`() = runTest {
        anchors = anchors + CrateAnchor(crateId = "gamma", worldKey = lobbyKey.asString(), x = 0, y = 64, z = 0)
        val service = service(this)
        val lobby = loadWorld(service, lobbyKey, UUID(8L, 8L))
        val arena = loadWorld(service)
        runServer()
        val lobbyDisplays = entities.filterValues { it.world === lobby }.keys.toSet()
        assertEquals(mapOf("gamma" to 1), holograms(lobby))

        unloadWorld(service, arena)
        DisplayLifecycleListener(service).onChunkLoad(ChunkLoadEvent(chunk(lobby, 0), false))
        runServer()

        assertEquals(mapOf("gamma" to 1), holograms(lobby))
        assertEquals(lobbyDisplays, entities.keys)
        assertEquals(emptyList<String>(), reported)
    }

    @Test
    fun `a world that unloads before its queued displays spawn draws nothing into the world that loads after it`() = runTest {
        val service = service(this)
        val first = loadWorld(service)
        testScheduler.advanceUntilIdle()
        // The three global tasks of the load events, then the four region tasks they queue, which queue the spawns.
        repeat(7) { serverThread.removeFirst().run() }
        assertEquals(emptyMap<String, Int>(), holograms())

        unloadWorld(service, first)
        val second = loadWorld(service)
        runServer()

        assertEquals(mapOf("alpha" to 1, "beta" to 1), holograms(second))
        assertEquals(2, entities.size)
        assertEquals(emptyList<String>(), reported)
    }

    /**
     * Loads a new world under [key] with the id [id], with every chunk loaded, and fires the events a world load and
     * the player who arrives in it fire: the load of the world, then the load of the chunks 0 and 1.
     */
    private fun TestScope.loadWorld(
        service: DisplayService,
        key: NamespacedKey = arenaKey,
        id: UUID = UUID(7L, 7L),
    ): World {
        val world = mockk<World>()
        every { world.key } returns key
        every { world.uid } returns id
        every { world.isChunkLoaded(any(), any()) } returns true
        every { world.minHeight } returns -64
        every { world.loadedChunks } returns arrayOf(chunk(world, 0), chunk(world, 1))
        every { world.spawn(any<Location>(), TextDisplay::class.java, any<Consumer<in TextDisplay>>()) } answers {
            spawn(world, firstArg(), thirdArg())
        }
        every { world.getNearbyEntities(any<Location>(), any(), any(), any()) } answers {
            val center = firstArg<Location>()
            entities.values
                .filter { live ->
                    live.world === world &&
                        abs(live.location.x - center.x) <= secondArg<Double>() &&
                        abs(live.location.y - center.y) <= thirdArg<Double>() &&
                        abs(live.location.z - center.z) <= arg<Double>(3)
                }
                .map { it.entity }
        }
        loadedWorlds[key] = world
        val worlds = AnchorWorldListener(anchorService, service, this)
        val chunks = DisplayLifecycleListener(service)
        worlds.onWorldLoad(WorldLoadEvent(world))
        chunks.onChunkLoad(ChunkLoadEvent(chunk(world, 0), false))
        chunks.onChunkLoad(ChunkLoadEvent(chunk(world, 1), false))
        return world
    }

    /** Fires the unload of [world], then unloads it, which discards its display entities. */
    private fun TestScope.unloadWorld(service: DisplayService, world: World) {
        AnchorWorldListener(anchorService, service, this).onWorldUnload(WorldUnloadEvent(world))
        loadedWorlds.remove(world.key)
        entities.values.removeIf { it.world === world }
    }

    /** The chunk [x], 0 of [world], which holds the live displays whose block is in it. */
    private fun chunk(world: World, x: Int): Chunk {
        val chunk = mockk<Chunk>()
        every { chunk.world } returns world
        every { chunk.x } returns x
        every { chunk.z } returns 0
        every { chunk.entities } answers {
            entities.values
                .filter { it.world === world && (it.location.blockX shr 4) == x && (it.location.blockZ shr 4) == 0 }
                .map { it.entity }
                .toTypedArray()
        }
        return chunk
    }

    private fun spawn(world: World, location: Location, configure: Consumer<in TextDisplay>): TextDisplay {
        val id = UUID.randomUUID()
        val data = HashMap<NamespacedKey, Any>()
        val tags = mutableSetOf<String>()
        val container = mockk<PersistentDataContainer>()
        every { container.set(any<NamespacedKey>(), any<PersistentDataType<Any, Any>>(), any<Any>()) } answers {
            data[firstArg()] = thirdArg()
        }
        every { container.has(any<NamespacedKey>(), any<PersistentDataType<Any, Any>>()) } answers { firstArg<NamespacedKey>() in data }
        every { container.get(any<NamespacedKey>(), any<PersistentDataType<Any, Any>>()) } answers { data[firstArg()] }
        val entity = mockk<TextDisplay>(relaxed = true)
        every { entity.uniqueId } returns id
        every { entity.persistentDataContainer } returns container
        every { entity.scoreboardTags } returns tags
        every { entity.addScoreboardTag(any()) } answers { tags.add(firstArg()) }
        every { entity.remove() } answers {
            entities.remove(id)
            Unit
        }
        configure.accept(entity)
        entities[id] = LiveDisplay(entity, world, location, data)
        return entity
    }

    /** Runs the coroutines, then every task queued on the server thread, the tasks those queue included. */
    private fun TestScope.runServer() {
        testScheduler.advanceUntilIdle()
        while (serverThread.isNotEmpty()) {
            serverThread.removeFirst().run()
            testScheduler.advanceUntilIdle()
        }
    }

    /** How many live displays each crate has, in [world] when given. */
    private fun holograms(world: World? = null): Map<String, Int> =
        entities.values
            .filter { world == null || it.world === world }
            .groupingBy { it.data[ownerIdKey] as String }
            .eachCount()

    private fun service(scope: CoroutineScope) = DisplayService(
        scheduler = scheduler,
        crateManager = crateManager,
        anchorService = anchorService,
        factory = factory,
        pluginScope = scope,
        renderLine = Component::text,
    )
}
