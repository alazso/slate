package so.alaz.slate.opening

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateOpenEligibility
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.taffy.platform.EntityUnavailableException

/**
 * Opens crates for players, one opening of a player and a crate at a time. The eligibility checks, the physical key
 * work and the events of an opening run on the player's thread. When that thread takes no task, because the player is
 * offline, has left and rejoined, or Slate is disabling, a call returns a failure with
 * [FailureReason.PLAYER_UNAVAILABLE] and throws nothing.
 */
class OpenService(
    private val crateManager: CrateManager,
    private val keyService: KeyService,
    private val openingPipeline: OpeningPipeline,
) {
    /**
     * [OpeningPipeline.preflight] with virtual keys for the crate [crateId], or null when no such crate is loaded. The
     * eligibility of [player] is read on the player's thread. Returns [OpenPreflightResult.Blocked] with
     * [FailureReason.PLAYER_UNAVAILABLE] when that thread takes no task.
     */
    suspend fun preflightById(
        player: Player,
        crateId: String,
        amount: Int = 1,
    ): OpenPreflightResult? = preflightById(player, crateId, amount, eligibility = null)

    /**
     * [preflightById] with [eligibility], the result of [so.alaz.slate.crate.CrateEligibilityService.canOpen] read on
     * the player's thread, or null to read it there.
     */
    suspend fun preflightById(
        player: Player,
        crateId: String,
        amount: Int,
        eligibility: CrateOpenEligibility?,
    ): OpenPreflightResult? {
        val crate = crateManager.byId(crateId) ?: return null
        return try {
            openingPipeline.preflight(
                player = player,
                crate = crate,
                keyType = KeyType.Virtual,
                checkCooldown = true,
                amount = amount,
                eligibility = eligibility,
            )
        } catch (_: EntityUnavailableException) {
            OpenPreflightResult.Blocked(FailureReason.PLAYER_UNAVAILABLE)
        }
    }

    /**
     * [OpeningPipeline.maxAffordable] with virtual keys for the crate [crateId], or 0 when no such crate is loaded or
     * the player's thread takes no task.
     */
    suspend fun maxAffordable(player: Player, crateId: String, cap: Int): Int =
        maxAffordable(player, crateId, cap, eligibility = null)

    /** [maxAffordable] with [eligibility], as [preflightById] takes it. */
    suspend fun maxAffordable(player: Player, crateId: String, cap: Int, eligibility: CrateOpenEligibility?): Int {
        val crate = crateManager.byId(crateId) ?: return 0
        return try {
            openingPipeline.maxAffordable(player, crate, cap, eligibility = eligibility)
        } catch (_: EntityUnavailableException) {
            0
        }
    }

    suspend fun cooldownRemainingMillis(player: Player, crateId: String): Long {
        val crate = crateManager.byId(crateId) ?: return 0L
        return openingPipeline.cooldownRemainingMillis(player.uniqueId, crate)
    }

    /**
     * Opens the crate [crateId] [amount] times for [player] with virtual keys, stopping at the first failure. An
     * attempt whose player's thread takes no task before its key is consumed stops the batch with
     * [FailureReason.PLAYER_UNAVAILABLE], having consumed no key and charged no currency for it. An attempt whose
     * currency cost is not charged after its key is consumed stops the batch with [FailureReason.PAYMENT_FAILED] or
     * [FailureReason.INSUFFICIENT_CURRENCY], with its key refunded.
     */
    suspend fun openById(player: Player, crateId: String, amount: Int): OpenBatchResult {
        val crate = crateManager.byId(crateId) ?: return OpenBatchResult.MissingCrate(crateId)
        return withOpenLock(player.uniqueId, crate.id) {
            if (openingPipeline.isCooldownActive(player.uniqueId, crate)) {
                return@withOpenLock OpenBatchResult.Executed(
                    crateId = crate.id,
                    opened = 0,
                    attempted = amount.coerceAtLeast(1),
                    failure = OpeningResult.Failure(FailureReason.ON_COOLDOWN),
                )
            }
            var opened = 0
            var failure: OpeningResult.Failure? = null
            val attempts = amount.coerceAtLeast(1)
            val batchId = UUID.randomUUID()
            try {
                for (i in 0 until attempts) {
                    val requestId = "cmd:${player.uniqueId}:${crate.id}:$batchId:$i"
                    val result = executeOrUnavailable(
                        player = player,
                        crate = crate,
                        keyType = KeyType.Virtual,
                        requestId = requestId,
                        checkCooldown = false,
                        writeCooldown = false,
                    )
                    when (result) {
                        is OpeningResult.Success -> opened++
                        is OpeningResult.Failure -> {
                            failure = result
                            break
                        }
                    }
                }
            } finally {
                if (opened > 0) {
                    withContext(NonCancellable) { openingPipeline.setCooldownNow(player.uniqueId, crate) }
                }
            }
            OpenBatchResult.Executed(crateId = crate.id, opened = opened, attempted = attempts, failure = failure)
        }
    }

    /**
     * Opens [crate] once for [player], with the physical key [heldItem] when it is a key of [crate] and with a virtual
     * key otherwise. Returns a failure with [FailureReason.PLAYER_UNAVAILABLE], having consumed no key and charged no
     * currency, when the player's thread takes no task before the key is consumed.
     */
    suspend fun openFromInteraction(player: Player, crate: CrateDefinition, heldItem: ItemStack?): OpeningResult {
        val keyType = if (heldItem != null && keyService.isKey(heldItem) && keyService.getCrateForKey(heldItem)?.id == crate.id) {
            KeyType.Physical
        } else {
            KeyType.Virtual
        }
        return withOpenLock(player.uniqueId, crate.id) {
            val requestId = "interact:${player.uniqueId}:${crate.id}:${System.nanoTime()}"
            executeOrUnavailable(player, crate, keyType, requestId = requestId)
        }
    }

    private suspend fun executeOrUnavailable(
        player: Player,
        crate: CrateDefinition,
        keyType: KeyType,
        requestId: String,
        checkCooldown: Boolean = true,
        writeCooldown: Boolean = true,
    ): OpeningResult =
        try {
            openingPipeline.execute(player, crate, keyType, requestId, checkCooldown, writeCooldown)
        } catch (_: EntityUnavailableException) {
            OpeningResult.Failure(FailureReason.PLAYER_UNAVAILABLE)
        }

    private suspend fun <T> withOpenLock(playerId: UUID, crateId: String, block: suspend () -> T): T {
        val key = OpenKey(playerId, crateId)
        val mutex = locks.computeIfAbsent(key) { Mutex() }
        return try {
            mutex.withLock { block() }
        } finally {
            if (!mutex.isLocked) {
                locks.remove(key, mutex)
            }
        }
    }

    private data class OpenKey(val playerId: UUID, val crateId: String)

    private val locks = ConcurrentHashMap<OpenKey, Mutex>()
}

sealed class OpenBatchResult {
    data class MissingCrate(val crateId: String) : OpenBatchResult()
    data class Executed(
        val crateId: String,
        val opened: Int,
        val attempted: Int,
        val failure: OpeningResult.Failure?,
    ) : OpenBatchResult() {
        val failedReason: FailureReason?
            get() = failure?.reason
    }
}
