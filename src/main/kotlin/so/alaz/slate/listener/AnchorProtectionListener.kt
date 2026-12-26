package so.alaz.slate.listener

import com.destroystokyo.paper.event.block.BlockDestroyEvent
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.PistonMoveReaction
import org.bukkit.block.data.Directional
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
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
import org.bukkit.event.block.LeavesDecayEvent
import org.bukkit.event.block.SpongeAbsorbEvent
import org.bukkit.event.block.TNTPrimeEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.world.PortalCreateEvent
import org.bukkit.event.world.StructureGrowEvent
import so.alaz.slate.crate.anchor.AnchorService

/**
 * Keeps every anchored block in place against changes of the world: entity and block explosions, pistons, fire,
 * flowing liquids, buckets that players or dispensers empty into it, portals and End platforms that are created over
 * it, entities that change blocks (endermen, withers, ravagers, falling blocks, trampling), and blocks that burn,
 * fade, form, spread, decay, lose their support, are primed, absorbed or grown over. The hologram of an anchor stays
 * because its block stays: no handler removes a display or an anchor. A player who breaks an anchored block is
 * handled by [CrateInteractListener]. The anchor cache is kept by world key, so the anchored blocks of a world are
 * protected from the moment it loads, and [AnchorWorldListener] reads the anchors of a world that loads again from
 * storage.
 *
 * Each handler runs on the thread that owns the block, which on Folia is the block's region thread, and reads only
 * the event, the blocks it names and the anchor cache of [anchors], which is safe from any thread. Every handler
 * runs at [EventPriority.LOWEST], so the plugins that handle the event later get it cancelled or without the
 * anchored blocks.
 */
class AnchorProtectionListener(
    private val anchors: AnchorService,
) : Listener {
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        event.blockList().removeIf { anchored(it) }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        event.blockList().removeIf { anchored(it) }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        if (pistonReachesAnchor(event.block, event.blocks, event.direction, extending = true)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        if (pistonReachesAnchor(event.block, event.blocks, event.direction, extending = false)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBurn(event: BlockBurnEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /** Fire spreading into the block, and grass, mycelium, vines, sculk and the other blocks that spread. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSpread(event: BlockSpreadEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /**
     * Snow, ice, concrete, stone and the other blocks that form, copper that weathers, and the blocks entities form,
     * such as frosted ice and snow trails, which [org.bukkit.event.block.EntityBlockFormEvent] reports through the
     * handlers of [BlockFormEvent].
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onForm(event: BlockFormEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /** Ice and snow that melt, coral that dies, farmland that dries out. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFade(event: BlockFadeEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onLeavesDecay(event: LeavesDecayEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /**
     * Water or lava that flows into the block, and a dragon egg that teleports away from it. A liquid that flows out
     * of an anchored block, such as a waterlogged one, still flows, since that leaves the block in place.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFlow(event: BlockFromToEvent) {
        val eggLeaves = anchored(event.block) && event.block.type == Material.DRAGON_EGG
        if (eggLeaves || anchored(event.toBlock)) event.isCancelled = true
    }

    /**
     * Endermen, withers, ravagers, silverfish, sheep, trampling, projectiles that break blocks, doors broken by
     * zombies, and a gravity block that starts to fall or lands on the block.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /** A block that loses its support, and the other blocks the server destroys outside of a player's break. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDestroy(event: BlockDestroyEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onTntPrime(event: TNTPrimeEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSpongeAbsorb(event: SpongeAbsorbEvent) {
        event.blocks.removeIf { anchored(it) }
    }

    /**
     * A dispenser that faces the block dispenses nothing, since a bucket it empties into a block that cannot hold the
     * liquid, such as a torch or a flower, replaces that block even when the [BlockDestroyEvent] of it is cancelled.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDispense(event: BlockDispenseEvent) {
        val dispenser = event.block
        if (dispenser.type != Material.DISPENSER) return
        val facing = (dispenser.blockData as? Directional)?.facing ?: return
        if (anchored(dispenser.getRelative(facing))) event.isCancelled = true
    }

    /**
     * A bucket a player empties into the block, aiming at the face of a neighbour that points into it. Water or lava
     * replaces a block that cannot hold it, such as a player head or a torch, even when the [BlockDestroyEvent] of it
     * is cancelled, and water fills a block that can hold it.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        if (anchored(event.block)) event.isCancelled = true
    }

    /**
     * A portal that would replace the block is not created: a nether portal with the frame and platform the server
     * builds at its exit, or the End platform. The server places their blocks even when the [BlockDestroyEvent] of a
     * block they replace is cancelled.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPortalCreate(event: PortalCreateEvent) {
        if (event.blocks.any { anchored(it) }) event.isCancelled = true
    }

    /** A tree or a huge mushroom that would replace the block grows nowhere, so no part of it is left out. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onStructureGrow(event: StructureGrowEvent) {
        if (event.blocks.any { anchored(it) }) event.isCancelled = true
    }

    /** Bone meal that would change the block, such as moss spreading over it, changes no block. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFertilize(event: BlockFertilizeEvent) {
        if (event.blocks.any { anchored(it) }) event.isCancelled = true
    }

    /**
     * Whether the piston at [piston], moving [blocks], reaches an anchored block: one of [blocks], which holds the
     * blocks it moves and those it destroys, a block that one it moves is moved into, or the block its head extends
     * into or retracts from. A block it destroys has the [PistonMoveReaction.BREAK] reaction and moves nowhere.
     * [direction] is used only when the piston's block data has no facing.
     */
    private fun pistonReachesAnchor(
        piston: Block,
        blocks: List<Block>,
        direction: BlockFace,
        extending: Boolean,
    ): Boolean {
        // The facing of the block data, since a retract event reports the piston's facing or the opposite one.
        val facing = (piston.blockData as? Directional)?.facing ?: direction
        val movement = if (extending) facing else facing.oppositeFace
        if (anchored(piston.getRelative(facing))) return true
        return blocks.any {
            anchored(it) || (anchored(it.getRelative(movement)) && it.pistonMoveReaction != PistonMoveReaction.BREAK)
        }
    }

    private fun anchored(block: Block): Boolean =
        anchors.crateIdAtCached(block.world, block.x, block.y, block.z) != null

    private fun anchored(state: BlockState): Boolean =
        anchors.crateIdAtCached(state.world, state.x, state.y, state.z) != null
}
