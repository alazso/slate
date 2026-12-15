package so.alaz.slate.key

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.jetbrains.annotations.VisibleForTesting
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.EntityUnavailableException

/** A give of [amount] physical keys of the crate [crateId] to a player, held until [plugin] has loaded its items. */
data class HeldKeyGive(
    val playerId: UUID,
    val playerName: String,
    val crateId: String,
    val amount: Int,
    val plugin: CustomItemPlugin,
)

/** What [HeldKeyGives.give] did: gave keys at once, or held the give until the key's item plugin has loaded. */
sealed class PhysicalKeyGive {
    /** [given] keys were put in the player's inventory; the rest did not fit. */
    data class Given(val given: Int) : PhysicalKeyGive()

    /** The give is held until [plugin] has loaded its items. */
    data class Held(val plugin: CustomItemPlugin) : PhysicalKeyGive()
}

/**
 * Physical key gives that arrived while the item plugin of the key was still loading its items. They are held in
 * memory, not in storage, and [deliverReady] gives each one once its plugin has loaded its items and its player is
 * online, also when the player joins later. A give whose player's thread takes no task stays held until the player
 * joins again. A give still held when [close] runs, or one that cannot be given, is logged
 * as a warning that names the player, the crate, the amount and the command that gives the keys again.
 *
 * Thread-safe.
 */
internal class HeldKeyGives(
    private val scope: CoroutineScope,
    private val keyService: KeyService,
    private val crates: (String) -> CrateDefinition?,
    private val onlinePlayer: (UUID) -> Player?,
    private val loading: (CustomItemPlugin) -> Boolean,
) : Listener {
    private val lock = Any()
    private val held = mutableListOf<HeldKeyGive>()
    private var closed = false

    /**
     * Gives [amount] physical keys of [crate] to [player] through [KeyService.givePhysicalKeys], or holds the give
     * when the key's item plugin is still loading its items.
     *
     * @throws CrateConfigException naming the crate and the reason when the key cannot be built for another reason
     */
    suspend fun give(player: Player, crate: CrateDefinition, amount: Int): PhysicalKeyGive =
        try {
            PhysicalKeyGive.Given(keyService.givePhysicalKeys(player, crate, amount))
        } catch (stillLoading: ItemPluginLoadingException) {
            hold(HeldKeyGive(player.uniqueId, player.name, crate.id, amount, stillLoading.plugin))
            PhysicalKeyGive.Held(stillLoading.plugin)
        }

    /**
     * Holds a give of [amount] physical keys of [crate] to the offline player [playerId], named [playerName], when the
     * item plugin of the key is still loading its items. The keys are given once that plugin has loaded its items and
     * the player is online. Returns null, holding nothing, for a key that no item plugin builds and when its plugin is
     * not loading its items.
     */
    fun holdForOffline(playerId: UUID, playerName: String, crate: CrateDefinition, amount: Int): PhysicalKeyGive.Held? {
        val plugin = crate.keyDefinition.provider.plugin ?: return null
        if (!loading(plugin)) return null
        hold(HeldKeyGive(playerId, playerName, crate.id, amount, plugin))
        return PhysicalKeyGive.Held(plugin)
    }

    /** The gives held now, in the order they arrived. */
    @VisibleForTesting
    fun held(): List<HeldKeyGive> = synchronized(lock) { held.toList() }

    /**
     * Gives every held give whose plugin is no longer loading its items to its player, when that player is online,
     * each in a coroutine of the scope. The others stay held.
     */
    fun deliverReady() {
        val ready = synchronized(lock) {
            val due = held.filter { !loading(it.plugin) && onlinePlayer(it.playerId) != null }
            held.removeAll(due)
            due
        }
        ready.forEach { give -> scope.launch { deliver(give) } }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        val waiting = synchronized(lock) { held.any { it.playerId == event.player.uniqueId } }
        if (waiting) deliverReady()
    }

    /**
     * Takes every held give, logs each one as a warning and gives them back. A give that is held again afterwards
     * is logged at once. Slate calls this while it disables.
     */
    fun close(): List<HeldKeyGive> {
        val left = synchronized(lock) {
            closed = true
            held.toList().also { held.clear() }
        }
        left.forEach { logNotGiven(it) }
        return left
    }

    private fun hold(give: HeldKeyGive) {
        val accepted = synchronized(lock) {
            if (!closed) held += give
            !closed
        }
        if (!accepted) {
            logNotGiven(give)
            return
        }
        LogUtil.info(
            "Holding ${give.amount} physical key(s) of crate '${give.crateId}' for ${give.playerName} until " +
                "${give.plugin.plugin()} has loaded its items",
        )
        if (!loading(give.plugin)) deliverReady()
    }

    private suspend fun deliver(give: HeldKeyGive) {
        val player = onlinePlayer(give.playerId)
        if (player == null) {
            requeue(give)
            return
        }
        val crate = crates(give.crateId)
        if (crate == null) {
            logNotGiven(give, "the crate is no longer loaded")
            return
        }
        try {
            val given = keyService.givePhysicalKeys(player, crate, give.amount)
            LogUtil.info(
                "Gave $given/${give.amount} held physical key(s) of crate '${crate.id}' to ${player.name} now that " +
                    "${give.plugin.plugin()} has loaded its items",
            )
            if (given < give.amount) {
                LogUtil.warn(
                    "${give.amount - given} held physical key(s) of crate '${crate.id}' did not fit in the inventory " +
                        "of ${player.name} (${give.playerId}) and were not given",
                )
            }
        } catch (stillLoading: ItemPluginLoadingException) {
            requeue(give.copy(plugin = stillLoading.plugin))
        } catch (_: EntityUnavailableException) {
            requeue(give)
        } catch (cancelled: CancellationException) {
            requeue(give)
            throw cancelled
        } catch (refused: CrateConfigException) {
            logNotGiven(give, refused.message ?: "the key could not be built")
        } catch (failure: Exception) {
            LogUtil.error("keys", "Failed to give held physical keys of crate ${give.crateId}", failure)
            logNotGiven(give, "giving them failed")
        }
    }

    private fun requeue(give: HeldKeyGive) {
        val accepted = synchronized(lock) {
            if (!closed) held += give
            !closed
        }
        if (!accepted) logNotGiven(give)
    }

    private fun logNotGiven(give: HeldKeyGive, reason: String = "${give.plugin.plugin()} had not loaded its items") {
        LogUtil.warn(
            "${give.amount} held physical key(s) of crate '${give.crateId}' were not given to ${give.playerName} " +
                "(${give.playerId}): $reason; give them again with " +
                "/slate key give ${give.playerName} ${give.crateId} ${give.amount} --physical",
        )
    }
}
