package so.alaz.slate.listener

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.bukkit.Location

/**
 * The anchored blocks each player was told to break again to confirm the removal of their anchor. A refused break
 * arms its block for that player for a window. A dig the player starts at an armed block before the window ends
 * confirms the break that dig ends, however long the block takes to mine, so a block that takes longer to mine than
 * the window can still be confirmed in survival. A dig the player stops before the block breaks confirms nothing.
 * Safe from any thread.
 */
class AnchorBreakConfirmations(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** The armed blocks, with the time their window ends. */
    private val armed = ConcurrentHashMap<Target, Long>()

    /** The armed blocks whose player started a dig before their window ended. */
    private val confirmedDigs = ConcurrentHashMap.newKeySet<Target>()

    /**
     * Records that [playerId] started breaking the block at [location]. The dig confirms its break when the block is
     * armed for [playerId] and its window has not ended, and confirms nothing otherwise.
     */
    fun digStarted(playerId: UUID, location: Location) {
        val target = Target.of(playerId, location)
        val windowEnd = armed[target]
        if (windowEnd != null && windowEnd > clock()) confirmedDigs += target else confirmedDigs -= target
    }

    /** Records that [playerId] stopped breaking the block at [location] before it broke. */
    fun digStopped(playerId: UUID, location: Location) {
        if (confirmedDigs.isEmpty()) return
        confirmedDigs -= Target.of(playerId, location)
    }

    /**
     * Whether the break of the block at [location] by [playerId] is confirmed: a dig of it was confirmed, or the block
     * is armed for [playerId] and its window has not ended. A confirmed break disarms the block. A break that is not
     * confirmed arms the block for [windowMillis].
     */
    fun confirm(playerId: UUID, location: Location, windowMillis: Long): Boolean {
        val now = clock()
        armed.entries.removeIf { it.value <= now }
        val target = Target.of(playerId, location)
        val windowEnd = armed.remove(target)
        if (confirmedDigs.remove(target) || (windowEnd != null && windowEnd > now)) return true
        armed[target] = now + windowMillis
        return false
    }

    /** Disarms every block armed for [playerId]. */
    fun forget(playerId: UUID) {
        armed.keys.removeIf { it.playerId == playerId }
        confirmedDigs.removeIf { it.playerId == playerId }
    }

    private data class Target(
        val playerId: UUID,
        val world: String,
        val x: Int,
        val y: Int,
        val z: Int,
    ) {
        companion object {
            fun of(playerId: UUID, location: Location) = Target(
                playerId = playerId,
                world = location.world?.key?.asString().orEmpty(),
                x = location.blockX,
                y = location.blockY,
                z = location.blockZ,
            )
        }
    }
}
