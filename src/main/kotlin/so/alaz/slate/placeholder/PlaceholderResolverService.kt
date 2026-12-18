package so.alaz.slate.placeholder

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.function.Supplier
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.future
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CratePreviewAccess
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.key.KeyService
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.PlaceholderCache
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.ThreadTag

/**
 * Answers the placeholders `%slate_<params>%` from one [PlaceholderCache] keyed by player and request, without
 * waiting on the calling thread.
 *
 * [resolve] returns the last value a refresh gave, or an empty string until the first refresh of that value has
 * completed. A refresh reads the database in a coroutine of [scope], so a read that waits for a running restore of
 * storage keeps the last value in place without blocking anyone. A refresh that reads a player's inventory, world,
 * location or permissions runs on the thread that owns the player, through [dispatcher] with [ThreadTag.entity]. A
 * value from crate files alone is computed on the calling thread and is in the cache when [resolve] returns.
 *
 * [forget] drops the values of a player, as when the player quits, and [clear] drops every value, as on a reload and
 * when Slate disables. A refresh that fails is logged by the cache through [logger] and reported to [errors] under
 * `placeholder`.
 *
 * Thread-safe: every method may be called from any thread.
 */
class PlaceholderResolverService(
    private val crates: (String) -> CrateDefinition?,
    private val keys: KeyService,
    private val storage: StorageService,
    private val anchors: AnchorService,
    private val eligibility: CrateEligibilityService,
    private val dispatcher: Dispatcher,
    private val scope: CoroutineScope,
    logger: Logger,
    private val errors: ErrorReports,
    private val onlinePlayer: (UUID) -> Player? = { Bukkit.getPlayer(it) },
    private val playerByName: (String) -> Player? = { Bukkit.getPlayerExact(it) },
    private val playerName: (UUID) -> String? = { Bukkit.getOfflinePlayer(it).name },
    private val clock: Clock = Clock.systemUTC(),
    timeToLive: Duration = TIME_TO_LIVE,
    maximumEntries: Int = MAXIMUM_ENTRIES,
) {
    private val cache = PlaceholderCache<CacheKey>(timeToLive, maximumEntries, logger)
    private val keysByPlayer = ConcurrentHashMap<UUID, MutableSet<CacheKey>>()

    /**
     * The value of the placeholder `%slate_<params>%`, or null when [params] names no Slate placeholder or
     * resolving it failed. Never waits: a value whose first refresh has not completed is an empty string.
     */
    fun resolve(player: Player?, params: String): String? {
        val request = PlaceholderRequestParser.parse(params) ?: return null
        return runCatching { answer(player, request) }
            .onFailure { LogUtil.error(SOURCE, "Failed to resolve placeholder %slate_${request.key}%", it) }
            .getOrNull()
    }

    /** Drops every value kept for the player with [id]. */
    fun forget(id: UUID) {
        keysByPlayer.remove(id)?.forEach(cache::forget)
    }

    /** Drops every value. A refresh still running stores nothing. */
    fun clear() {
        keysByPlayer.clear()
        cache.clear()
    }

    private fun answer(player: Player?, request: PlaceholderRequest): String? = when (request.key) {
        "keys" -> forPlayerCrate(player, request) { id, crate ->
            read { keys.getVirtualKeys(id, crate.id) }
                .thenCombine(onPlayer(id) { keys.countPhysicalKeys(it, crate) }) { virtual, physical ->
                    (virtual + physical).toString()
                }
        }

        "virtual_keys" -> forPlayerCrate(player, request) { id, crate ->
            read { keys.getVirtualKeys(id, crate.id).toString() }
        }

        "physical_keys" -> forPlayerCrate(player, request) { id, crate ->
            onPlayer(id) { keys.countPhysicalKeys(it, crate).toString() }
        }

        "pity" -> forPlayerCrate(player, request) { id, crate ->
            read { storage.getPityCount(id, crate.id).toString() }
        }

        "cooldown", "cooldown_remaining", "cooldown_active" -> cooldown(player, request)

        "opens" -> forPlayerCrate(player, request) { id, crate ->
            read { storage.countOpens(id, crate.id).toString() }
        }

        "opens_remaining" -> forPlayerCrate(player, request) { id, crate ->
            if (crate.maxPulls < 0) {
                CompletableFuture.completedFuture("unlimited")
            } else {
                read { (crate.maxPulls - storage.countOpens(id, crate.id)).coerceAtLeast(0).toString() }
            }
        }

        "total_opened" -> {
            val id = player?.uniqueId ?: return NOT_AVAILABLE
            cached(id, request) { read { storage.countTotalOpens(id).toString() } }
        }

        "eligibility_open" -> forPlayerCrate(player, request) { id, crate ->
            onPlayer(id) { eligibility.canOpen(it, crate).allowed.toString() }
        }

        "eligibility_preview" -> forPlayerCrate(player, request) { id, crate ->
            onPlayer(id) { (CratePreviewAccess.refusal(it, crate, eligibility) == null).toString() }
        }

        "crate_name" -> fromCrate(request) { it.name }
        "crate_state" -> fromCrate(request) { it.lifecycle.state.name.lowercase() }
        "crate_required_keys" -> fromCrate(request) { it.requiredKeys.toString() }
        "crate_mode" -> fromCrate(request) { it.selection.mode.name.lowercase() }
        "crate_structure" -> fromCrate(request) { it.selection.structure.name.lowercase() }
        "crate_tiers" -> fromCrate(request) { it.tiers.size.toString() }
        "crate_prizes" -> fromCrate(request) { it.prizes.size.toString() }

        "top_reward", "top_chance", "rarest_reward", "rarest_chance" -> fromCrate(request) { crate ->
            ProbabilityVariableService.crateVariables(crate.id)[request.key] ?: NOT_AVAILABLE
        }

        "reward_chance", "reward_effective_chance", "reward_tier" -> {
            if (request.args.size < 2) return null
            val crate = crates(request.args[0]) ?: return NOT_AVAILABLE
            cached(null, request) {
                val variables = ProbabilityVariableService.rewardVariables(crate.id, request.args[1])
                val value = when (request.key) {
                    "reward_tier" -> variables["tier"]
                    "reward_effective_chance" -> variables["effective_chance"]
                    else -> variables["chance"]
                }
                CompletableFuture.completedFuture(value ?: NOT_AVAILABLE)
            }
        }

        "latest_open" -> {
            if (request.args.size < 2) return null
            val crate = crates(request.args[0]) ?: return NOT_AVAILABLE
            val uuid = runCatching { UUID.fromString(request.args[1]) }.getOrNull() ?: return NOT_AVAILABLE
            cached(null, request) { read { storage.getLatestOpen(uuid, crate.id)?.prizeName ?: NOT_AVAILABLE } }
        }

        "last_winner" -> forCrate(request) { crate ->
            read {
                val latest = storage.getLatestOpen(crate.id)
                if (latest == null) NOT_AVAILABLE else playerName(latest.uuid) ?: latest.uuid.toString()
            }
        }

        "last_prize" -> forCrate(request) { crate ->
            read { storage.getLatestOpen(crate.id)?.prizeName ?: NOT_AVAILABLE }
        }

        "crate_open_total" -> forCrate(request) { crate ->
            read { storage.countTotalOpens(crate.id).toString() }
        }

        "pending_count" -> {
            val target = if (request.args.isNotEmpty()) playerByName(request.args.first()) else player
            val id = target?.uniqueId ?: return "0"
            cached(id, PlaceholderRequest(request.key, emptyList())) {
                read { storage.getPendingPrizes(id).size.toString() }
            }
        }

        "anchor_count" -> cached(null, request) {
            read {
                val all = anchors.allAnchors()
                val crateId = request.args.firstOrNull()
                if (crateId == null) {
                    all.size.toString()
                } else {
                    all.count { it.crateId.equals(crateId, ignoreCase = true) }.toString()
                }
            }
        }

        "recent_operation_state" -> cached(null, request) {
            read {
                storage.listRecentOpenOperations(1).firstOrNull()?.state?.name?.lowercase() ?: "none"
            }
        }

        else -> null
    }

    /**
     * `cooldown` and `cooldown_remaining` give the time left as `<m>m <s>s` or `ready`, and `cooldown_active` gives
     * whether time is left. The cache keeps the instant the cooldown ends, so the time left counts down on every call.
     */
    private fun cooldown(player: Player?, request: PlaceholderRequest): String {
        val id = player?.uniqueId ?: return NOT_AVAILABLE
        val crate = crateOf(request) ?: return NOT_AVAILABLE
        val readyAt = cachedOrNull(id, PlaceholderRequest(COOLDOWN_READY_AT, listOf(crate.id))) {
            read { cooldownReadyAt(id, crate).toString() }
        }?.toLongOrNull() ?: return EMPTY
        val remaining = Duration.between(clock.instant(), Instant.ofEpochMilli(readyAt))
        val active = !remaining.isZero && !remaining.isNegative
        return when {
            request.key == "cooldown_active" -> active.toString()
            active -> formatDuration(remaining)
            else -> "ready"
        }
    }

    /** The epoch millisecond at which the cooldown of [crate] ends for the player with [id], or 0 when none runs. */
    private suspend fun cooldownReadyAt(id: UUID, crate: CrateDefinition): Long {
        val cooldown = Duration.ofMillis(crate.cooldown.inWholeMilliseconds)
        if (cooldown.isZero || cooldown.isNegative) return 0
        val lastOpen = storage.getCooldown(id, crate.id) ?: return 0
        return lastOpen.plus(cooldown).toEpochMilli()
    }

    private fun forPlayerCrate(
        player: Player?,
        request: PlaceholderRequest,
        refresh: (UUID, CrateDefinition) -> CompletableFuture<String>,
    ): String {
        val id = player?.uniqueId ?: return NOT_AVAILABLE
        val crate = crateOf(request) ?: return NOT_AVAILABLE
        return cached(id, request) { refresh(id, crate) }
    }

    private fun forCrate(request: PlaceholderRequest, refresh: (CrateDefinition) -> CompletableFuture<String>): String {
        val crate = crateOf(request) ?: return NOT_AVAILABLE
        return cached(null, request) { refresh(crate) }
    }

    private fun fromCrate(request: PlaceholderRequest, value: (CrateDefinition) -> String): String =
        forCrate(request) { CompletableFuture.completedFuture(value(it)) }

    private fun crateOf(request: PlaceholderRequest): CrateDefinition? = request.args.firstOrNull()?.let(crates)

    private fun cached(playerId: UUID?, request: PlaceholderRequest, refresh: () -> CompletableFuture<String>): String =
        cachedOrNull(playerId, request, refresh) ?: EMPTY

    /**
     * The value [cache] keeps for [request] of the player with [playerId], or of no player when it is null. A refresh
     * whose player is gone, or that Slate disabling refuses or cancels, gives no value and logs nothing. Any other
     * failure of a refresh is reported to [errors] and keeps the last value.
     */
    private fun cachedOrNull(
        playerId: UUID?,
        request: PlaceholderRequest,
        refresh: () -> CompletableFuture<String>,
    ): String? {
        val key = CacheKey(playerId, request)
        if (playerId != null) {
            keysByPlayer.computeIfAbsent(playerId) { ConcurrentHashMap.newKeySet() }.add(key)
        }
        return cache.get(key) { refresh().handle(::withoutGone) }
    }

    private fun withoutGone(value: String?, failure: Throwable?): String? =
        when (val cause = (failure as? CompletionException)?.cause ?: failure) {
            null -> value
            is EntityUnavailableException, is RejectedExecutionException, is CancellationException -> null
            else -> {
                errors.report(SOURCE, cause)
                throw CompletionException(cause)
            }
        }

    /** Starts [block] in [scope] and returns its future. */
    private fun <T> read(block: suspend () -> T): CompletableFuture<T> = scope.future { block() }

    /**
     * Runs [task] with the player online under [id] on the thread that owns that player, and returns its future,
     * which fails with [EntityUnavailableException] when no player is online under [id].
     */
    private fun <T> onPlayer(id: UUID, task: (Player) -> T): CompletableFuture<T> =
        dispatcher.dispatch(ThreadTag.entity(id), Supplier { task(onlinePlayer(id) ?: throw EntityUnavailableException(id)) })

    private fun formatDuration(duration: Duration): String {
        val seconds = duration.seconds.coerceAtLeast(0)
        val minutes = seconds / 60
        val remSeconds = seconds % 60
        return if (minutes > 0) {
            "${minutes}m ${remSeconds}s"
        } else {
            "${remSeconds}s"
        }
    }

    private data class CacheKey(val playerId: UUID?, val request: PlaceholderRequest)

    companion object {
        /** How old a value may be before the next request refreshes it. */
        val TIME_TO_LIVE: Duration = Duration.ofSeconds(3)

        /** The most values kept at once. */
        const val MAXIMUM_ENTRIES = 10_000

        private const val SOURCE = "placeholder"
        private const val NOT_AVAILABLE = "N/A"
        private const val EMPTY = ""
        private const val COOLDOWN_READY_AT = "cooldown_ready_at"
    }
}
