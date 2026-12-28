package so.alaz.slate.listener

import com.destroystokyo.paper.event.block.BlockDestroyEvent
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.bukkit.ExplosionResult
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.TreeType
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.PistonMoveReaction
import org.bukkit.block.data.type.Dispenser
import org.bukkit.block.data.type.Piston
import org.bukkit.entity.Enderman
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.Player
import org.bukkit.entity.Snowman
import org.bukkit.entity.TNTPrimed
import org.bukkit.entity.Wither
import org.bukkit.event.block.BlockBurnEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFadeEvent
import org.bukkit.event.block.BlockFertilizeEvent
import org.bukkit.event.block.BlockFormEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockSpreadEvent
import org.bukkit.event.block.EntityBlockFormEvent
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.block.SpongeAbsorbEvent
import org.bukkit.event.block.TNTPrimeEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.util.Vector
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.CrateAnchor
import so.alaz.slate.display.DisplayService
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.test.RaceRunner

class AnchorProtectionListenerTest {
    private val world = mockk<World>()
    private val otherWorld = mockk<World>()
    private val storage = mockk<StorageService>()
    private val displays = mockk<DisplayService>()
    private lateinit var anchors: AnchorService
    private lateinit var listener: AnchorProtectionListener

    /** The anchored block of the crate `demo`. */
    private val anchor = Triple(10, 64, 10)

    @BeforeEach
    fun setUp() {
        every { world.key } returns NamespacedKey.minecraft("overworld")
        every { otherWorld.key } returns NamespacedKey.minecraft("the_nether")
        coEvery { storage.listCrateAnchors() } returns listOf(CrateAnchor("demo", "minecraft:overworld", 10, 64, 10))
        anchors = AnchorService(storage)
        runBlocking { anchors.warmCache() }
        listener = AnchorProtectionListener(anchors)
        mockkObject(SlateAPI)
        every { SlateAPI.displayService() } returns displays
        every { SlateAPI.anchorService() } returns anchors
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    /** A block of [inWorld] at [x], [y], [z] with the piston [reaction], whose neighbours are stone blocks. */
    private fun block(
        x: Int,
        y: Int,
        z: Int,
        inWorld: World = world,
        type: Material = Material.STONE,
        reaction: PistonMoveReaction = PistonMoveReaction.MOVE,
    ): Block {
        val block = mockk<Block>()
        every { block.world } returns inWorld
        every { block.x } returns x
        every { block.y } returns y
        every { block.z } returns z
        every { block.type } returns type
        every { block.pistonMoveReaction } returns reaction
        every { block.location } returns Location(inWorld, x.toDouble(), y.toDouble(), z.toDouble())
        every { block.getRelative(any<BlockFace>()) } answers {
            val face = firstArg<BlockFace>()
            block(x + face.modX, y + face.modY, z + face.modZ, inWorld)
        }
        return block
    }

    private fun anchoredBlock(type: Material = Material.STONE): Block = block(anchor.first, anchor.second, anchor.third, type = type)

    private fun state(x: Int, y: Int, z: Int): BlockState {
        val state = mockk<BlockState>()
        every { state.world } returns world
        every { state.x } returns x
        every { state.y } returns y
        every { state.z } returns z
        return state
    }

    /** A piston at [x], [y], [z] facing [facing]. */
    private fun piston(x: Int, y: Int, z: Int, facing: BlockFace): Block {
        val piston = block(x, y, z, type = Material.STICKY_PISTON)
        val data = mockk<Piston>()
        every { data.facing } returns facing
        every { piston.blockData } returns data
        return piston
    }

    /** A dispenser, or a block of [type], at [x], [y], [z] facing [facing]. */
    private fun dispenser(x: Int, y: Int, z: Int, facing: BlockFace, type: Material = Material.DISPENSER): Block {
        val dispenser = block(x, y, z, type = type)
        val data = mockk<Dispenser>()
        every { data.facing } returns facing
        every { dispenser.blockData } returns data
        return dispenser
    }

    private fun dispense(from: Block): BlockDispenseEvent =
        BlockDispenseEvent(from, mockk(relaxed = true), Vector(0, 0, 0)).also(listener::onDispense)

    /** That the anchor of `demo` is still stored and cached, and that no display of Slate was touched. */
    private fun assertAnchorAndHologramIntact() {
        assertEquals("demo", anchors.crateIdAtCached(world, anchor.first, anchor.second, anchor.third))
        coVerify(exactly = 0) { storage.removeCrateAnchor(any(), any(), any(), any()) }
        coVerify(exactly = 0) { storage.removeCrateAnchors(any(), any()) }
        verify { displays wasNot Called }
    }

    @Test
    fun `a TNT explosion destroys the blocks around an anchor and leaves the anchor and its hologram`() {
        val around = listOf(block(9, 64, 10), block(11, 64, 10), block(10, 65, 10))
        val blocks = (around + anchoredBlock()).toMutableList()
        val event = EntityExplodeEvent(
            mockk<TNTPrimed>(relaxed = true),
            Location(world, 10.0, 64.0, 11.0),
            blocks,
            1.0f,
            ExplosionResult.DESTROY,
        )

        listener.onEntityExplode(event)

        assertEquals(around, event.blockList())
        assertFalse(event.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a wither explosion and a bed explosion leave the anchor`() {
        val skull = EntityExplodeEvent(
            mockk<Wither>(relaxed = true),
            Location(world, 10.0, 64.0, 11.0),
            mutableListOf(anchoredBlock(), block(10, 63, 10)),
            1.0f,
            ExplosionResult.DESTROY,
        )
        val bed = BlockExplodeEvent(
            block(10, 64, 12),
            mockk(relaxed = true),
            mutableListOf(block(10, 64, 11), anchoredBlock()),
            1.0f,
            ExplosionResult.DESTROY,
        )

        listener.onEntityExplode(skull)
        listener.onBlockExplode(bed)

        assertEquals(1, skull.blockList().size)
        assertEquals(1, bed.blockList().size)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `an explosion in another world at the same coordinates is not changed`() {
        val sameSpot = block(anchor.first, anchor.second, anchor.third, otherWorld)
        val event = EntityExplodeEvent(
            mockk<TNTPrimed>(relaxed = true),
            Location(otherWorld, 10.0, 64.0, 11.0),
            mutableListOf(sameSpot),
            1.0f,
            ExplosionResult.DESTROY,
        )

        listener.onEntityExplode(event)

        assertEquals(listOf(sameSpot), event.blockList())
    }

    @Test
    fun `a piston cannot push the anchored block`() {
        val piston = piston(8, 64, 10, BlockFace.EAST)
        val event = BlockPistonExtendEvent(piston, listOf(block(9, 64, 10), anchoredBlock()), BlockFace.EAST)

        listener.onPistonExtend(event)

        assertTrue(event.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a piston cannot push a block into the anchor's position`() {
        val piston = piston(7, 64, 10, BlockFace.EAST)
        val event = BlockPistonExtendEvent(piston, listOf(block(8, 64, 10), block(9, 64, 10)), BlockFace.EAST)

        listener.onPistonExtend(event)

        assertTrue(event.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a piston head cannot extend into the anchor's position`() {
        val piston = piston(9, 64, 10, BlockFace.EAST)
        val event = BlockPistonExtendEvent(piston, emptyList(), BlockFace.EAST)

        listener.onPistonExtend(event)

        assertTrue(event.isCancelled)
    }

    @Test
    fun `a sticky piston cannot pull the anchored block, whichever direction the event names`() {
        val piston = piston(10, 64, 8, BlockFace.SOUTH)
        val pulled = listOf(anchoredBlock(Material.SLIME_BLOCK), block(10, 64, 11))
        val towardPiston = BlockPistonRetractEvent(piston, pulled, BlockFace.NORTH)
        val facing = BlockPistonRetractEvent(piston, pulled, BlockFace.SOUTH)

        listener.onPistonRetract(towardPiston)
        listener.onPistonRetract(facing)

        assertTrue(towardPiston.isCancelled)
        assertTrue(facing.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a sticky piston cannot pull a block into the anchor's position`() {
        val piston = piston(11, 64, 8, BlockFace.SOUTH)
        val slime = listOf(block(11, 64, 10, type = Material.SLIME_BLOCK), block(11, 64, 11, type = Material.SLIME_BLOCK))
        val event = BlockPistonRetractEvent(piston, slime + block(10, 64, 11), BlockFace.NORTH)

        listener.onPistonRetract(event)

        assertTrue(event.isCancelled)
    }

    @Test
    fun `a piston still moves when it destroys a block just before the anchor`() {
        val piston = piston(7, 64, 10, BlockFace.EAST)
        val torch = block(9, 64, 10, type = Material.TORCH, reaction = PistonMoveReaction.BREAK)
        val event = BlockPistonExtendEvent(piston, listOf(block(8, 64, 10), torch), BlockFace.EAST)

        listener.onPistonExtend(event)

        assertFalse(event.isCancelled)
    }

    @Test
    fun `a piston cannot destroy the anchored block`() {
        val piston = piston(10, 64, 8, BlockFace.SOUTH)
        val event = BlockPistonExtendEvent(piston, listOf(block(10, 64, 9), anchoredBlock(Material.TORCH)), BlockFace.SOUTH)

        listener.onPistonExtend(event)

        assertTrue(event.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `pistons away from the anchor still move`() {
        val extend = BlockPistonExtendEvent(
            piston(0, 64, 0, BlockFace.EAST),
            listOf(block(1, 64, 0), block(2, 64, 0)),
            BlockFace.EAST,
        )
        val retract = BlockPistonRetractEvent(piston(0, 70, 0, BlockFace.UP), listOf(block(0, 72, 0)), BlockFace.DOWN)
        val beside = BlockPistonExtendEvent(piston(9, 64, 11, BlockFace.SOUTH), listOf(block(9, 64, 12)), BlockFace.SOUTH)

        listener.onPistonExtend(extend)
        listener.onPistonRetract(retract)
        listener.onPistonExtend(beside)

        assertFalse(extend.isCancelled)
        assertFalse(retract.isCancelled)
        assertFalse(beside.isCancelled)
    }

    @Test
    fun `fire cannot burn the anchored block or spread into it`() {
        val burn = BlockBurnEvent(anchoredBlock(Material.OAK_PLANKS), block(10, 65, 10))
        val spread = BlockSpreadEvent(anchoredBlock(Material.AIR), block(10, 65, 10), mockk(relaxed = true))
        val burnBeside = BlockBurnEvent(block(11, 64, 10), null)

        listener.onBurn(burn)
        listener.onSpread(spread)
        listener.onBurn(burnBeside)

        assertTrue(burn.isCancelled)
        assertTrue(spread.isCancelled)
        assertFalse(burnBeside.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `liquids cannot flow into the anchored block and an anchored dragon egg does not teleport`() {
        val flowIn = BlockFromToEvent(block(10, 65, 10, type = Material.WATER), anchoredBlock())
        val flowOut = BlockFromToEvent(anchoredBlock(Material.CHEST), block(11, 64, 10))
        val egg = BlockFromToEvent(anchoredBlock(Material.DRAGON_EGG), block(14, 64, 13))
        val elsewhere = BlockFromToEvent(block(0, 64, 0, type = Material.LAVA), block(1, 64, 0))

        listener.onFlow(flowIn)
        listener.onFlow(flowOut)
        listener.onFlow(egg)
        listener.onFlow(elsewhere)

        assertTrue(flowIn.isCancelled)
        assertFalse(flowOut.isCancelled)
        assertTrue(egg.isCancelled)
        assertFalse(elsewhere.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `endermen, withers and falling blocks cannot change the anchored block`() {
        val air = mockk<org.bukkit.block.data.BlockData>(relaxed = true)
        val enderman = EntityChangeBlockEvent(mockk<Enderman>(relaxed = true), anchoredBlock(), air)
        val wither = EntityChangeBlockEvent(mockk<Wither>(relaxed = true), anchoredBlock(), air)
        val falls = EntityChangeBlockEvent(mockk<FallingBlock>(relaxed = true), anchoredBlock(Material.ANVIL), air)
        val elsewhere = EntityChangeBlockEvent(mockk<Enderman>(relaxed = true), block(3, 64, 3), air)

        listOf(enderman, wither, falls, elsewhere).forEach(listener::onEntityChangeBlock)

        assertTrue(enderman.isCancelled)
        assertTrue(wither.isCancelled)
        assertTrue(falls.isCancelled)
        assertFalse(elsewhere.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `the anchored block does not decay, fade, form, lose its support or prime`() {
        val decay = LeavesDecayEvent(anchoredBlock(Material.OAK_LEAVES))
        val fade = BlockFadeEvent(anchoredBlock(Material.ICE), mockk(relaxed = true))
        val form = BlockFormEvent(anchoredBlock(Material.WHITE_CONCRETE_POWDER), mockk(relaxed = true))
        val trail = EntityBlockFormEvent(mockk<Snowman>(relaxed = true), anchoredBlock(Material.AIR), mockk(relaxed = true))
        val support = BlockDestroyEvent(anchoredBlock(Material.TORCH), mockk(relaxed = true), mockk(relaxed = true), 0, true)
        val tnt = TNTPrimeEvent(anchoredBlock(Material.TNT), TNTPrimeEvent.PrimeCause.REDSTONE, null, null)
        val decayBeside = LeavesDecayEvent(block(10, 66, 10, type = Material.OAK_LEAVES))

        listener.onLeavesDecay(decay)
        listener.onFade(fade)
        listener.onForm(form)
        listener.onForm(trail)
        listener.onDestroy(support)
        listener.onTntPrime(tnt)
        listener.onLeavesDecay(decayBeside)

        assertTrue(decay.isCancelled)
        assertTrue(fade.isCancelled)
        assertTrue(form.isCancelled)
        assertTrue(trail.isCancelled)
        assertTrue(support.isCancelled)
        assertTrue(tnt.isCancelled)
        assertFalse(decayBeside.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a sponge leaves the anchored block and a tree or bone meal that would replace it does not grow`() {
        val absorbed = mutableListOf(state(10, 64, 10), state(10, 63, 10))
        val sponge = SpongeAbsorbEvent(block(10, 62, 10, type = Material.SPONGE), absorbed)
        val tree = StructureGrowEvent(
            Location(world, 10.0, 60.0, 10.0),
            TreeType.TREE,
            false,
            null,
            mutableListOf(state(10, 61, 10), state(10, 64, 10)),
        )
        val boneMeal = BlockFertilizeEvent(block(10, 63, 10, type = Material.MOSS_BLOCK), null, mutableListOf(state(10, 64, 10)))
        val treeElsewhere = StructureGrowEvent(Location(world, 0.0, 60.0, 0.0), TreeType.TREE, false, null, mutableListOf(state(0, 61, 0)))

        listener.onSpongeAbsorb(sponge)
        listener.onStructureGrow(tree)
        listener.onFertilize(boneMeal)
        listener.onStructureGrow(treeElsewhere)

        assertEquals(1, sponge.blocks.size)
        assertEquals(63, sponge.blocks.single().y)
        assertTrue(tree.isCancelled)
        assertTrue(boneMeal.isCancelled)
        assertFalse(treeElsewhere.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a dispenser that faces the anchored block dispenses nothing, and others dispense`() {
        val facingAnchor = dispense(dispenser(9, 64, 10, BlockFace.EAST))
        val facingAway = dispense(dispenser(9, 64, 10, BlockFace.WEST))
        val dropper = dispense(dispenser(10, 65, 10, BlockFace.DOWN, Material.DROPPER))

        assertTrue(facingAnchor.isCancelled)
        assertFalse(facingAway.isCancelled)
        assertFalse(dropper.isCancelled)
        assertAnchorAndHologramIntact()
    }

    private fun bucket(into: Block, clicked: Block, face: BlockFace, bucket: Material): PlayerBucketEmptyEvent =
        PlayerBucketEmptyEvent(
            mockk<Player>(relaxed = true),
            into,
            clicked,
            face,
            bucket,
            mockk<ItemStack>(relaxed = true),
            EquipmentSlot.HAND,
        ).also(listener::onBucketEmpty)

    @Test
    fun `a bucket a player empties into the anchored block is refused, and others empty`() {
        val water = bucket(anchoredBlock(Material.PLAYER_HEAD), block(9, 64, 10), BlockFace.EAST, Material.WATER_BUCKET)
        val lava = bucket(anchoredBlock(Material.TORCH), block(10, 63, 10), BlockFace.UP, Material.LAVA_BUCKET)
        val fish = bucket(anchoredBlock(Material.FLOWER_POT), block(10, 64, 11), BlockFace.NORTH, Material.COD_BUCKET)
        val beside = bucket(block(10, 65, 10, type = Material.AIR), anchoredBlock(), BlockFace.UP, Material.WATER_BUCKET)

        assertTrue(water.isCancelled)
        assertTrue(lava.isCancelled)
        assertTrue(fish.isCancelled)
        assertFalse(beside.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a portal or End platform that would replace the anchored block is not created`() {
        val platform = PortalCreateEvent(
            mutableListOf(state(10, 63, 10), state(10, 64, 10), state(11, 64, 10)),
            world,
            mockk<Player>(relaxed = true),
            PortalCreateEvent.CreateReason.END_PLATFORM,
        )
        val netherPair = PortalCreateEvent(
            mutableListOf(state(9, 64, 10), state(10, 64, 10)),
            world,
            null,
            PortalCreateEvent.CreateReason.NETHER_PAIR,
        )
        val elsewhere = PortalCreateEvent(
            mutableListOf(state(0, 64, 0), state(0, 65, 0)),
            world,
            null,
            PortalCreateEvent.CreateReason.FIRE,
        )

        listener.onPortalCreate(platform)
        listener.onPortalCreate(netherPair)
        listener.onPortalCreate(elsewhere)

        assertTrue(platform.isCancelled)
        assertTrue(netherPair.isCancelled)
        assertFalse(elsewhere.isCancelled)
        assertAnchorAndHologramIntact()
    }

    @Test
    fun `a cache rebuild keeps every stored anchor cached while it runs`() {
        val others = (0 until 2_000).map { CrateAnchor("other", "minecraft:overworld", it, 1, 0) }
        coEvery { storage.listCrateAnchors() } returns others + CrateAnchor("demo", "minecraft:overworld", 10, 64, 10)
        val rebuilding = AtomicBoolean(true)
        val leaves = anchoredBlock(Material.OAK_LEAVES)

        val decayed = RaceRunner.race(4) { index ->
            if (index == 0) {
                try {
                    runBlocking { repeat(200) { anchors.warmCache() } }
                } finally {
                    rebuilding.set(false)
                }
                0
            } else {
                var count = 0
                while (rebuilding.get()) {
                    val event = LeavesDecayEvent(leaves)
                    listener.onLeavesDecay(event)
                    if (!event.isCancelled) count++
                }
                count
            }
        }

        assertEquals(listOf(0, 0, 0, 0), decayed)
        assertEquals("other", anchors.crateIdAtCached(world, 1_999, 1, 0))
    }

    @Test
    fun `a cache rebuild drops the anchors no longer stored`() {
        coEvery { storage.listCrateAnchors() } returns listOf(CrateAnchor("demo", "minecraft:overworld", 0, 1, 0))

        runBlocking { anchors.warmCache() }

        assertEquals(null, anchors.crateIdAtCached(world, anchor.first, anchor.second, anchor.third))
        assertEquals("demo", anchors.crateIdAtCached(world, 0, 1, 0))
    }

    @Test
    fun `the protection reads the anchor cache from many threads while anchors are added`() {
        val threads = Executors.newFixedThreadPool(4)
        val failures = CopyOnWriteArrayList<Throwable>()
        val start = CountDownLatch(1)
        coEvery { storage.upsertCrateAnchor(any(), any(), any(), any(), any()) } returns Unit
        val leaves = anchoredBlock(Material.OAK_LEAVES)
        try {
            val readers = (1..3).map {
                threads.submit {
                    start.await()
                    repeat(2_000) {
                        val event = LeavesDecayEvent(leaves)
                        listener.onLeavesDecay(event)
                        if (!event.isCancelled) failures += AssertionError("an anchored block decayed")
                    }
                }
            }
            val writer = threads.submit {
                start.await()
                runBlocking {
                    repeat(500) { index -> anchors.addOrReplaceAnchor("other", Location(world, index.toDouble(), 10.0, 0.0)) }
                }
            }
            start.countDown()
            (readers + writer).forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            threads.shutdownNow()
        }

        assertEquals(emptyList<Throwable>(), failures.toList())
        assertEquals("other", anchors.crateIdAtCached(world, 499, 10, 0))
    }
}
