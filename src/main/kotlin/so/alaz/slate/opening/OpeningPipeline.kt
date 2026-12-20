package so.alaz.slate.opening

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.LongAdder
import java.util.function.Supplier
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bukkit.Bukkit
import org.bukkit.event.Event
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateOpenEligibility
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.event.CrateOpenPostEvent
import so.alaz.slate.event.CrateOpenPreEvent
import so.alaz.slate.event.CratePrizeWinEvent
import so.alaz.slate.event.KeyConsumeEvent
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.PityTracker
import so.alaz.slate.prize.PrizeEngine
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.slate.probability.ProbabilityEngine
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.LimitReservation
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.PendingParts
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.SnapshotJson
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.EconomyResult
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate
import so.alaz.taffy.platform.ThreadTag

/**
 * Opens crates. The currency costs and grants of a crate move money through [economy], the Vault economy found now, or
 * null when none is. Every balance read, withdraw and deposit runs on the thread [EconomyProvider.thread] names for the
 * player, through [dispatcher]. [crateFile] gives the path of the file a crate was loaded from, for the log.
 * [animator] shows the animation of an opening, or is null when none can be shown.
 */
class OpeningPipeline(
    private val keyService: KeyService,
    private val prizeEngine: PrizeEngine,
    private val pityTracker: PityTracker,
    private val storageService: StorageService,
    private val dispatcher: Dispatcher,
    private val crateEligibilityService: CrateEligibilityService,
    private val economy: () -> EconomyProvider? = { null },
    private val crateFile: (String) -> String? = { null },
    private val animator: () -> OpeningAnimator? = { so.alaz.slate.api.SlateAPI.guiService() },
) {
    private val openings = TaskGate()
    private val completed = LongAdder()

    /**
     * How many openings this pipeline completed: each whose key was consumed and whose prize was delivered, kept
     * pending, or was an empty roll. A bulk open counts each crate it opened. The total only grows. May be read from
     * any thread.
     */
    fun completedOpenings(): Long = completed.sum()

    /**
     * Whether [player] could open [crate] [amount] times now. [eligibility] is the result of
     * [CrateEligibilityService.canOpen] when the caller read it on the player's thread; when it is null, it is read
     * there through [runForPlayer]. Throws [EntityUnavailableException] when the player's thread takes no task.
     *
     * The balance is read only once the player holds the keys, and gives [FailureReason.PAYMENT_FAILED] when no
     * economy is registered with Vault, the economy's thread takes no task or the economy fails to answer.
     */
    suspend fun preflight(
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType = KeyType.Virtual,
        checkCooldown: Boolean = true,
        amount: Int = 1,
        eligibility: CrateOpenEligibility? = null,
    ): OpenPreflightResult {
        val requestedAmount = amount.coerceAtLeast(1)
        val eligibility = eligibility ?: dispatcher.runForPlayer(player) { crateEligibilityService.canOpen(player, crate) }
        if (!eligibility.allowed) {
            return OpenPreflightResult.Blocked(eligibility.failureReason ?: FailureReason.CANCELLED_BY_EVENT)
        }

        if (checkCooldown) {
            val cooldownRemaining = cooldownRemainingMillis(player.uniqueId, crate)
            if (cooldownRemaining > 0L) {
                return OpenPreflightResult.Blocked(
                    reason = FailureReason.ON_COOLDOWN,
                    cooldownRemainingMillis = cooldownRemaining,
                )
            }
        }

        if (crate.maxPulls != -1 && storageService.countOpens(player.uniqueId, crate.id) >= crate.maxPulls) {
            return OpenPreflightResult.Blocked(FailureReason.MAX_PULLS_REACHED)
        }

        val availableKeys = keyService.countKeys(player, crate, keyType)
        val requiredKeys = crate.requiredKeys * requestedAmount
        if (availableKeys < requiredKeys) {
            return OpenPreflightResult.Blocked(
                reason = if (availableKeys <= 0) FailureReason.NO_KEY else FailureReason.INSUFFICIENT_KEYS,
                requiredKeys = requiredKeys,
                availableKeys = availableKeys,
            )
        }

        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        if (currencyCosts.isNotEmpty()) {
            val economy = economy() ?: return OpenPreflightResult.Blocked(FailureReason.PAYMENT_FAILED)
            val total = currencyCosts.total().multiply(BigDecimal.valueOf(requestedAmount.toLong()))
            when (covers(economy, player.uniqueId, total)) {
                true -> Unit
                false -> return OpenPreflightResult.Blocked(FailureReason.INSUFFICIENT_CURRENCY)
                null -> return OpenPreflightResult.Blocked(FailureReason.PAYMENT_FAILED)
            }
        }

        return OpenPreflightResult.Ready(
            requiredKeys = requiredKeys,
            availableKeys = availableKeys,
            currencyCosts = currencyCosts,
            requestedAmount = requestedAmount,
        )
    }

    /**
     * Returns the highest amount the player can open right now without violating any preflight gate.
     *
     * Used by the bulk-open confirmation menu to populate its MAX button.
     * Bounded by `cap` so callers can stop at the server-wide `maxBulkOpenAmount`.
     */
    suspend fun maxAffordable(
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        cap: Int,
        keyType: KeyType = KeyType.Virtual,
        eligibility: CrateOpenEligibility? = null,
    ): Int {
        if (cap <= 0) return 0
        val baseline = preflight(player, crate, keyType, checkCooldown = true, amount = 1, eligibility = eligibility)
        if (baseline !is OpenPreflightResult.Ready) return 0
        val keysAvailable = baseline.availableKeys
        val maxByKeys = if (crate.requiredKeys <= 0) cap else keysAvailable / crate.requiredKeys
        val bound = maxByKeys.coerceAtMost(cap)
        if (bound <= 0) return 0

        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        if (currencyCosts.isEmpty()) return bound
        val economy = economy() ?: return 0
        val perOpen = currencyCosts.total().setScale(economy.scale(), RoundingMode.HALF_EVEN)
        if (perOpen.signum() <= 0) return bound
        val balance = onEconomyThreadOrNull(economy, player.uniqueId, "read the balance of ${player.name}") {
            economy.balance(player.uniqueId)
        } ?: return 0
        val maxByCost = balance.divide(perOpen, 0, RoundingMode.DOWN)
        return maxByCost.min(BigDecimal.valueOf(bound.toLong())).toInt().coerceAtLeast(0)
    }

    suspend fun isCooldownActive(
        playerId: UUID,
        crate: CrateDefinition,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = cooldownRemainingMillis(playerId, crate, nowMillis) > 0L

    suspend fun cooldownRemainingMillis(
        playerId: UUID,
        crate: CrateDefinition,
        nowMillis: Long = System.currentTimeMillis(),
    ): Long {
        val cooldown = storageService.getCooldown(playerId, crate.id) ?: return 0L
        if (!crate.cooldown.isPositive()) return 0L
        val elapsedMs = nowMillis - cooldown.toEpochMilli()
        val remaining = crate.cooldown.inWholeMilliseconds - elapsedMs
        return remaining.coerceAtLeast(0L)
    }

    suspend fun setCooldownNow(
        playerId: UUID,
        crate: CrateDefinition,
    ) {
        storageService.setCooldown(playerId, crate.id, java.time.Instant.now())
    }

    /**
     * Opens [crate] for [player]. Fails with [FailureReason.CANCELLED_BY_EVENT], and touches nothing, once [close]
     * has begun.
     *
     * The eligibility checks, the physical key work and the events run on the region thread owning [player] through
     * [runForPlayer]. When that thread takes no task before the key is consumed, because the player quit or Slate is
     * disabling, the opening is recorded as failed, nothing is consumed or charged, and [EntityUnavailableException]
     * is thrown. An opening cancelled before its key is consumed is recorded as failed and ends with its
     * [CancellationException]. Once the key is consumed, its cost is charged or the key is refunded, as [reserve]
     * describes, and an opening whose cost is charged runs to its end: its prize is delivered or kept pending.
     *
     * A player who quits or is kicked during the animation gets no part of the prize in the opening: its items,
     * messages and reward commands are kept pending for a claim, its currency grants are paid, and the receipt records
     * each step so. The opening then fails with [FailureReason.DELIVERY_FAILED], or with
     * [FailureReason.DELIVERY_INCOMPLETE] when nothing is kept pending.
     */
    suspend fun execute(
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType,
        requestId: String? = null,
        checkCooldown: Boolean = true,
        writeCooldown: Boolean = true,
    ): OpeningResult {
        if (!openings.enter()) {
            return OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT)
        }
        try {
            return open(player, crate, keyType, requestId, checkCooldown, writeCooldown)
        } finally {
            openings.exit()
        }
    }

    /**
     * Refuses every later opening, then waits up to [wait] for the running ones to end. Returns how many are still
     * running: 0 once all have ended. Slate calls this while it disables, after the scheduler has closed, so an
     * opening waiting on a player's thread or the economy's thread has resumed, and before storage closes, so the
     * openings record their prizes and refund the keys whose cost was not charged.
     */
    fun close(wait: java.time.Duration): Int = openings.close(wait)

    private suspend fun open(
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType,
        requestId: String?,
        checkCooldown: Boolean,
        writeCooldown: Boolean,
    ): OpeningResult {
        val request = requestId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        storageService.findOpenOperationByRequest(request, player.uniqueId, crate.id)?.let { existing ->
            return when (existing.state) {
                OpenOperationState.DELIVERED -> OpeningResult.Success(existing.prizeId ?: "__delivered__")
                OpenOperationState.RECOVERABLE -> OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
                OpenOperationState.FAILED -> OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT)
                OpenOperationState.CREATED,
                OpenOperationState.KEY_CONSUMED,
                OpenOperationState.PRIZE_SELECTED,
                -> OpeningResult.Failure(FailureReason.ALREADY_OPENING)
            }
        }
        val operation = ReceiptDraft(
            operationId = UUID.randomUUID().toString(),
            requestId = request,
            player = player,
            crate = crate,
            keyType = keyType,
        )

        val session = OpeningSession(player, crate, keyType)
        val settled = arrayOfNulls<KeyGate>(1)
        val gate = try {
            reserve(operation, checkCooldown) { settled[0] = it }
        } catch (unavailable: EntityUnavailableException) {
            withContext(NonCancellable) { refuse(operation, "player unavailable") }
            throw unavailable
        } catch (cancelled: CancellationException) {
            // A key consumed and charged before the cancellation reached this frame still leads to its prize.
            when (val reached = settled[0]) {
                is KeyGate.Consumed -> reached
                is KeyGate.Refused -> throw cancelled
                null -> {
                    withContext(NonCancellable) { refuse(operation, "cancelled before the key was consumed") }
                    throw cancelled
                }
            }
        }
        val skipAnimation = when (gate) {
            is KeyGate.Refused -> return gate.failure
            is KeyGate.Consumed -> gate.skipAnimation
        }
        session.keyConsumed = true

        // The key is consumed and the cost charged, so the prize is selected also when the opening is cancelled.
        val prize = withContext(NonCancellable) { selectAfterConsume(operation.operationId, player, crate, keyType) }
            .getOrElse { return OpeningResult.Failure(FailureReason.DELIVERY_FAILED) }
        session.selectedPrize = prize

        if (prize == null) {
            withContext(NonCancellable) {
                storageService.logOpen(player.uniqueId, crate.id, "__empty__", "Empty Roll", keyType)
                if (writeCooldown) {
                    setCooldownNow(player.uniqueId, crate)
                }
                storageService.updateOpenOperation(operation.operationId, OpenOperationState.DELIVERED, prizeId = "__empty__")
                storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.DELIVERED, "empty roll delivered")
            }
            completed.increment()
            fireForPlayer(player, CrateOpenPostEvent(player, crate))
            return OpeningResult.Success("__empty__")
        }

        val animationConfig = crate.animation
        var animationEnd = AnimationEnd.FINISHED
        if (animationConfig?.enabled == true && !skipAnimation) {
            val animator = animator()
            if (animator != null) {
                val decoys = crate.prizes
                    .filter { it.id != prize.id }
                    .shuffled()
                    .take(animationConfig.decoyCount.coerceAtLeast(0))
                animationEnd = runCatching {
                    animator.playAnimation(player, animationConfig, prize, decoys)
                }.onFailure {
                    if (it !is CancellationException && it !is EntityUnavailableException) {
                        LogUtil.error("opening", "Animation phase failed for crate ${crate.id}", it)
                    }
                }.getOrDefault(AnimationEnd.FINISHED)
            }
        }
        val playerLeft = animationEnd == AnimationEnd.PLAYER_LEFT

        val delivery = DeliveryLog(prize)
        withContext(NonCancellable) {
            afterConsume(operation.operationId, "record the delivery steps of prize ${prize.id} as attempted") {
                storageService.updateOpenReceipt(operation.operationId, OpenReceiptUpdate(deliverySteps = delivery.steps()))
            }
        }
        if (playerLeft) {
            keepForPlayerWhoLeft(session, operation.operationId, delivery)
        } else {
            deliverPrize(session, operation.operationId, delivery)
        }
        if (!delivery.allConfirmed()) {
            // The key is consumed, so what is left of the prize is recorded also when the opening was cancelled.
            val remaining = delivery.pendingParts()
            val messagesOwed = delivery.messagesPending()
            val queued = remaining != null || messagesOwed
            var kept = queued
            withContext(NonCancellable) {
                // The open_log row counts this opening toward max-pulls, as for a delivered prize.
                afterConsume(operation.operationId, "log the opening of crate ${crate.id} for ${player.name}") {
                    storageService.logOpen(player.uniqueId, crate.id, prize.id, prize.name, keyType)
                }
                afterConsume(operation.operationId, "mark the opening of prize ${prize.id} recoverable") {
                    storageService.updateOpenOperation(
                        operation.operationId,
                        OpenOperationState.RECOVERABLE,
                        prizeId = prize.id,
                        errorMessage = delivery.problems(),
                    )
                }
                afterConsume(operation.operationId, "record the delivery steps of prize ${prize.id}") {
                    storageService.updateOpenReceipt(operation.operationId, OpenReceiptUpdate(deliverySteps = delivery.steps()))
                }
                val step = when {
                    playerLeft && queued -> "$PLAYER_LEFT_REASON, prize queued pending"
                    playerLeft -> PLAYER_LEFT_REASON
                    queued -> "delivery incomplete, rest queued pending"
                    else -> "delivery incomplete"
                }
                afterConsume(operation.operationId, "record the incomplete delivery of prize ${prize.id}") {
                    storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.RECOVERABLE, step)
                }
                // Written after the receipt holds its final state and delivery steps, so a claim that gives this
                // pending prize and closes the receipt is never overwritten by this opening. A receipt write that
                // fails is logged and does not stop the pending prize from being written. A pending prize that
                // cannot be written is logged with what it owes, and the receipt records it.
                if (queued) {
                    val snapshot = snapshot(prize, remaining ?: PendingParts(), delivery.leftovers(), delivery.unbuiltItems())
                        .copy(messages = if (messagesOwed) renderMessages(crate.id, prize) else emptyList())
                    try {
                        storageService.addPendingSnapshot(player.uniqueId, crate.id, prize.id, snapshot, operation.operationId)
                    } catch (failure: Exception) {
                        kept = false
                        LogUtil.error(
                            "opening",
                            "Could not keep prize '${prize.id}' of crate '${crate.id}' pending for ${player.name} " +
                                "(${player.uniqueId}), open operation ${operation.operationId}; give it by hand: " +
                                SnapshotJson.write(snapshot),
                            failure,
                        )
                        afterConsume(operation.operationId, "record that prize ${prize.id} could not be kept pending") {
                            storageService.appendOpenOperationStep(
                                operation.operationId,
                                OpenOperationState.RECOVERABLE,
                                PENDING_NOT_STORED,
                            )
                        }
                    }
                }
            }
            completed.increment()
            return OpeningResult.Failure(
                if (kept) FailureReason.DELIVERY_FAILED else FailureReason.DELIVERY_INCOMPLETE,
            )
        }

        // The prize was given, so the opening is recorded as delivered also when it was cancelled meanwhile.
        withContext(NonCancellable) {
            storageService.logOpen(player.uniqueId, crate.id, prize.id, prize.name, keyType)
            if (writeCooldown) {
                setCooldownNow(player.uniqueId, crate)
            }
            storageService.updateOpenOperation(operation.operationId, OpenOperationState.DELIVERED, prizeId = prize.id)
            afterConsume(operation.operationId, "record the delivery steps of prize ${prize.id}") {
                storageService.updateOpenReceipt(operation.operationId, OpenReceiptUpdate(deliverySteps = delivery.steps()))
            }
            storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.DELIVERED, "prize delivered")
        }
        completed.increment()
        fireForPlayer(player, CrateOpenPostEvent(player, crate))
        fireForPlayer(player, CratePrizeWinEvent(player, crate, prize))
        return OpeningResult.Success(prize.id)
    }

    /**
     * Fires the [KeyConsumeEvent], counts the pity of a crate with pity enabled and selects the prize of an opening
     * whose key is consumed and whose cost is charged, and records the selection with the pity count before and after
     * the opening, the seed, the first number drawn and the chance of the outcome. A crate without pity enabled reads
     * and writes no pity count. A prize of the guaranteed tier resets the count, after the selection that records the
     * count after the reset is written. Call without being cancellable. Storage writes that fail are logged and do not
     * stop the opening: a pity count that cannot be read selects the prize without pity and records no pity count. A
     * selection that throws is logged as an error naming the player, the crate and what was taken from the player, and
     * gives a failed [Result].
     */
    private suspend fun selectAfterConsume(
        operationId: String,
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType,
    ): Result<Prize?> {
        fireForPlayer(player, KeyConsumeEvent(player, crate, keyType))
        val pity = crate.pityConfig?.takeIf { it.enabled }
        val pityCount = if (pity == null) {
            null
        } else {
            try {
                pityTracker.increment(player.uniqueId, crate.id)
            } catch (failure: Exception) {
                LogUtil.error("opening", "Could not count the pity of crate ${crate.id} for ${player.name}; the prize is selected without pity", failure)
                null
            }
        }
        val selection = try {
            prizeEngine.select(
                crate = crate,
                pityTier = pity?.guaranteedTier?.takeIf { pityCount != null && pityCount >= pity.opensRequired },
                pityCount = pityCount ?: 0,
            )
        } catch (failure: Exception) {
            LogUtil.error(
                "opening",
                "Could not select a prize of crate ${crate.id} for ${player.name} (${player.uniqueId}) after " +
                    "${taken(crate)}; no prize was given or kept pending. Give the player a prize or refund by hand",
                failure,
            )
            afterConsume(operationId, "record the failed prize selection") {
                storageService.updateOpenOperation(operationId, OpenOperationState.KEY_CONSUMED, errorMessage = "prize selection failed")
                storageService.appendOpenOperationStep(operationId, OpenOperationState.KEY_CONSUMED, "prize selection failed")
            }
            return Result.failure(failure)
        }
        val selected = selection.prize
        val resetsPity = selected != null && pity != null && selected.tier == pity.guaranteedTier
        val receipt = OpenReceiptUpdate(
            pityBefore = pityCount?.let { (it - 1).coerceAtLeast(0) },
            pityAfter = pityCount?.let { if (resetsPity) 0 else it },
            rollValue = selection.rollValue,
            rollSeed = selection.seed,
            effectiveChance = selection.effectiveChance,
        )
        afterConsume(operationId, "record the selected prize") {
            storageService.updateOpenOperation(operationId, OpenOperationState.PRIZE_SELECTED, prizeId = selected?.id)
            storageService.updateOpenReceipt(operationId, receipt)
            storageService.appendOpenOperationStep(operationId, OpenOperationState.PRIZE_SELECTED, "prize selected")
        }
        if (resetsPity) {
            afterConsume(operationId, "reset the pity of crate ${crate.id} for ${player.name}") {
                pityTracker.reset(player.uniqueId, crate.id)
            }
        }
        return Result.success(selected)
    }

    /** What an opening of [crate] takes from the player: its keys, and its currency costs when it has any. */
    private fun taken(crate: CrateDefinition): String {
        val costs = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        val keys = "consuming ${crate.requiredKeys} key(s)"
        return if (costs.isEmpty()) keys else "$keys and charging ${costs.total().toPlainString()}"
    }

    /** Runs [write], a storage write made once the key is consumed, and logs its failure with [what] instead of throwing it. */
    private suspend fun afterConsume(operationId: String, what: String, write: suspend () -> Unit) {
        try {
            write()
        } catch (failure: Exception) {
            LogUtil.error("opening", "Could not $what for open operation $operationId; the opening goes on", failure)
        }
    }

    /**
     * Checks that the player of [operation] may open its crate now, then consumes its key and charges its currency
     * costs, in that order. Returns [KeyGate.Refused], with a failed receipt written, when a check fails, a pre-open
     * event listener cancels, the key cannot be consumed or the cost is not charged. The eligibility checks and whether
     * the animation is skipped are read in one task on the player's thread.
     *
     * The balance is checked before the key is consumed, and read only once the player holds the keys, so a player
     * without a key or without the money loses nothing. Throws [EntityUnavailableException] when the player's thread
     * takes no task before the key is consumed, and the [CancellationException] of an opening cancelled before then,
     * with nothing consumed or charged and no receipt written. From the key consume on, the work runs without being
     * cancellable, as [consumeAndCharge] describes, and [settled] receives its outcome before it is returned.
     */
    private suspend fun reserve(
        operation: ReceiptDraft,
        checkCooldown: Boolean,
        settled: (KeyGate) -> Unit,
    ): KeyGate {
        val player = operation.player
        val crate = operation.crate
        val keyType = operation.keyType
        val (eligibility, skipAnimation) = dispatcher.runForPlayer(player) {
            crateEligibilityService.canOpen(player, crate) to skipsAnimation(player, crate)
        }
        if (!eligibility.allowed) {
            refuse(operation, "eligibility failed: ${eligibility.failureReason}")
            return KeyGate.Refused(OpeningResult.Failure(eligibility.failureReason ?: FailureReason.CANCELLED_BY_EVENT))
        }

        if (checkCooldown && isCooldownActive(player.uniqueId, crate)) {
            refuse(operation, "cooldown active")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.ON_COOLDOWN))
        }

        if (crate.maxPulls != -1) {
            val opens = storageService.countOpens(player.uniqueId, crate.id)
            operation.limitReservations = listOf(LimitReservation(LimitReservation.MAX_PULLS, opens, crate.maxPulls))
            if (opens >= crate.maxPulls) {
                refuse(operation, "max pulls reached")
                return KeyGate.Refused(OpeningResult.Failure(FailureReason.MAX_PULLS_REACHED))
            }
        }

        val availableKeys = keyService.countKeys(player, crate, keyType)
        if (availableKeys < crate.requiredKeys) {
            val reason = if (availableKeys <= 0) FailureReason.NO_KEY else FailureReason.INSUFFICIENT_KEYS
            refuse(operation, "insufficient keys: required=${crate.requiredKeys}, available=$availableKeys")
            return KeyGate.Refused(
                OpeningResult.Failure(
                    reason = reason,
                    requiredKeys = crate.requiredKeys,
                    availableKeys = availableKeys,
                ),
            )
        }

        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        val economy = if (currencyCosts.isEmpty()) null else economy()
        if (currencyCosts.isNotEmpty()) {
            if (economy == null) {
                refuse(operation, "no economy is registered with Vault")
                return KeyGate.Refused(OpeningResult.Failure(FailureReason.PAYMENT_FAILED))
            }
            when (covers(economy, player.uniqueId, currencyCosts.total())) {
                true -> Unit

                false -> {
                    refuse(operation, "insufficient currency")
                    return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
                }

                null -> {
                    refuse(operation, "the balance could not be read")
                    return KeyGate.Refused(OpeningResult.Failure(FailureReason.PAYMENT_FAILED))
                }
            }
        }

        val preEvent = CrateOpenPreEvent(player, crate, keyType)
        dispatcher.runForPlayer(player) { Bukkit.getPluginManager().callEvent(preEvent) }
        // An opening cancelled while the event ran ends here, before it consumes a key or charges currency.
        currentCoroutineContext().ensureActive()
        if (preEvent.isCancelled) {
            refuse(operation, "cancelled by event")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT))
        }

        return withContext(NonCancellable) {
            consumeAndCharge(operation, economy, currencyCosts, skipAnimation).also(settled)
        }
    }

    /**
     * Consumes the key of the crate of [operation] and writes its receipt, then charges [costs] through [economy] in
     * one task on the economy's thread. Call without being cancellable, so the key and the money always settle.
     *
     * A virtual key is taken in the transaction that writes the receipt in state [OpenOperationState.KEY_CONSUMED], so
     * a debit never commits without its receipt. A physical key is removed from the player's inventory on the player's
     * thread, outside any transaction, and the receipt is written right after the removal, with the step
     * `physical key removed` as its first state; when that write fails, the key is given back.
     *
     * Throws [EntityUnavailableException], with no key consumed, when the player's thread takes no task for a physical
     * key. Each place the opening can stop from the consume on leaves:
     * - the key not consumed: nothing taken, and a failed receipt;
     * - the receipt of a virtual key not written, because storage failed: nothing taken, and the failure thrown;
     * - the receipt of a physical key not written, because storage failed: the key given back and the failure thrown;
     * - the economy's thread taking no task, because Slate is disabling: no money moved, the key refunded and the
     *   operation failed;
     * - a withdraw that is not [EconomyResult.moved], or that throws before it started, an [IllegalArgumentException]
     *   for an amount the economy cannot take included: the costs charged before it given back, the key refunded and
     *   the operation failed, with the crate file and the setting of the amount logged;
     * - a withdraw that throws after it started, whose money may have moved: the same, with an error logged that asks
     *   staff to check the player's balance;
     * - every cost charged: the operation continues with the key consumed and the money taken, and the total charged
     *   on the receipt, also when recording the withdraw fails, which is logged.
     *
     * Each of these logs names the crate file and the setting of the amount.
     */
    private suspend fun consumeAndCharge(
        operation: ReceiptDraft,
        economy: EconomyProvider?,
        costs: List<CrateCost.CurrencyCost>,
        skipAnimation: Boolean,
    ): KeyGate {
        val player = operation.player
        val crate = operation.crate
        val keyType = operation.keyType
        val operationId = operation.operationId
        val recorded = when (keyType) {
            KeyType.Virtual -> storageService.recordOpenOperation(
                operation.create(OpenOperationState.KEY_CONSUMED, "key consumed", keysDebited = crate.requiredKeys),
                debitVirtualKeys = true,
            ) != null

            KeyType.Physical -> keyService.consumeKey(player, crate, keyType) && try {
                storageService.recordOpenOperation(
                    operation.create(OpenOperationState.KEY_CONSUMED, "physical key removed", keysDebited = crate.requiredKeys),
                    debitVirtualKeys = false,
                )
                true
            } catch (failure: Exception) {
                refundKey(operationId, player, crate, keyType, receiptWritten = false)
                throw failure
            }
        }
        if (!recorded) {
            refuse(operation, "key consume failed")
            val remainingKeys = try {
                keyService.countKeys(player, crate, keyType)
            } catch (_: EntityUnavailableException) {
                0
            }
            return KeyGate.Refused(
                OpeningResult.Failure(
                    reason = FailureReason.INSUFFICIENT_KEYS,
                    requiredKeys = crate.requiredKeys,
                    availableKeys = remainingKeys,
                ),
            )
        }
        if (costs.isEmpty() || economy == null) {
            return KeyGate.Consumed(skipAnimation)
        }

        val total = costs.total()
        afterConsume(operationId, "record the start of the withdraw of the cost of crate ${crate.id}") {
            storageService.appendOpenOperationStep(
                operationId,
                OpenOperationState.KEY_CONSUMED,
                "currency_withdraw started total=${total.toPlainString()}",
            )
        }
        val charge = try {
            dispatcher.dispatch(economy.thread(player.uniqueId), Supplier { charge(economy, player.uniqueId, costs) }).await()
        } catch (_: RejectedExecutionException) {
            Charge.NotRun
        } catch (_: EntityUnavailableException) {
            Charge.NotRun
        }
        if (charge is Charge.Charged) {
            afterConsume(operationId, "record the withdraw of the cost of crate ${crate.id}") {
                storageService.updateOpenReceipt(operationId, OpenReceiptUpdate(amountCharged = total))
                storageService.appendOpenOperationStep(
                    operationId,
                    OpenOperationState.KEY_CONSUMED,
                    "currency_withdraw success count=${costs.size}",
                )
            }
            return KeyGate.Consumed(skipAnimation)
        }

        refundKey(operationId, player, crate, keyType, receiptWritten = true)
        val where = "crate ${crate.id} (${crateFile(crate.id) ?: "crates/${crate.id}.yml"})"
        if (charge is Charge.Stopped) {
            logGiveBackFailures(player, where, charge.notGivenBack)
        }
        val reason = when (charge) {
            Charge.Charged -> error("a charged opening is not refunded")
            Charge.NotRun -> {
                LogUtil.warn(
                    "The economy took no task for the cost at ${costs.joinToString { it.setting }} of $where for " +
                        "${player.name}, so no money moved and the key was refunded",
                )
                failOperation(operationId, "currency withdraw not run: the economy's thread took no task")
                FailureReason.PAYMENT_FAILED
            }

            is Charge.NotMoved -> {
                val status = charge.result.status()
                failOperation(operationId, "currency withdraw failed: $status ${charge.result.message().orEmpty()}".trim())
                LogUtil.warn(
                    "The economy did not take ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of " +
                        "$where from ${player.name}: $status ${charge.result.message().orEmpty()}".trim() + "; the key was refunded",
                )
                if (status == EconomyResult.Status.INSUFFICIENT) FailureReason.INSUFFICIENT_CURRENCY else FailureReason.PAYMENT_FAILED
            }

            is Charge.Refused -> {
                LogUtil.warn(
                    "The economy cannot take the amount ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} " +
                        "of $where: ${charge.failure.message}; the key of ${player.name} was refunded",
                )
                failOperation(operationId, "currency withdraw refused the amount at ${charge.cost.setting}")
                FailureReason.PAYMENT_FAILED
            }

            is Charge.Failed -> {
                LogUtil.error(
                    "opening",
                    "The withdraw of ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of $where from " +
                        "${player.name} failed before it started, so no money moved; the key was refunded",
                    charge.failure,
                )
                failOperation(operationId, "currency withdraw failed before it started")
                FailureReason.PAYMENT_FAILED
            }

            is Charge.Unknown -> {
                LogUtil.error(
                    "opening",
                    "The withdraw of ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of $where from " +
                        "${player.name} failed after it started, so the money may have moved; the key was refunded. " +
                        "Check the balance of ${player.name}",
                    charge.failure,
                )
                failOperation(operationId, "currency withdraw outcome unknown")
                FailureReason.PAYMENT_FAILED
            }
        }
        return KeyGate.Refused(OpeningResult.Failure(reason))
    }

    /**
     * Withdraws each of [costs] from [playerId] through [economy], in order, and stops at the first that is not
     * charged, giving back the ones charged before it. Runs on the thread [EconomyProvider.thread] names for the player.
     */
    private fun charge(economy: EconomyProvider, playerId: UUID, costs: List<CrateCost.CurrencyCost>): Charge {
        val charged = mutableListOf<CrateCost.CurrencyCost>()
        for (cost in costs) {
            var started = false
            val result = try {
                economy.withdraw(playerId, cost.amount) {
                    started = true
                    true
                }
            } catch (failure: Throwable) {
                if (failure !is Exception && failure !is LinkageError) throw failure
                val notGivenBack = giveBack(economy, playerId, charged)
                return when {
                    started -> Charge.Unknown(cost, failure, notGivenBack)
                    failure is IllegalArgumentException -> Charge.Refused(cost, failure, notGivenBack)
                    else -> Charge.Failed(cost, failure, notGivenBack)
                }
            }
            if (!result.moved()) {
                return Charge.NotMoved(cost, result, giveBack(economy, playerId, charged))
            }
            charged += cost
        }
        return Charge.Charged
    }

    /** Deposits each of [charged] back to [playerId], and gives the ones that were not given back with the reason. */
    private fun giveBack(
        economy: EconomyProvider,
        playerId: UUID,
        charged: List<CrateCost.CurrencyCost>,
    ): List<Pair<CrateCost.CurrencyCost, String>> = charged.mapNotNull { cost ->
        val reason = try {
            val result = economy.deposit(playerId, cost.amount)
            if (result.moved()) null else "${result.status()} ${result.message().orEmpty()}".trim()
        } catch (failure: Exception) {
            "${failure.javaClass.simpleName}: ${failure.message}"
        } catch (failure: LinkageError) {
            "${failure.javaClass.simpleName}: ${failure.message}"
        }
        reason?.let { cost to it }
    }

    private fun logGiveBackFailures(
        player: org.bukkit.entity.Player,
        where: String,
        notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>,
    ) {
        notGivenBack.forEach { (cost, reason) ->
            LogUtil.error(
                "Could not give back ${cost.amount.toPlainString()} charged at ${cost.setting} of $where to " +
                    "${player.name} (${player.uniqueId}): $reason. Pay it back by hand",
            )
        }
    }

    /**
     * Gives back the keys [consumeAndCharge] consumed: virtual keys through [KeyService.giveVirtualKeys], and physical
     * keys into the player's inventory, with a virtual key of the crate for each one that does not fit or that the
     * player's thread does not take, as when Slate is disabling. A refund that fails is logged as an error that names
     * the player and the keys. The refund is added as a step of the receipt [operationId] when [receiptWritten]. Call
     * without being cancellable.
     */
    private suspend fun refundKey(
        operationId: String,
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType,
        receiptWritten: Boolean,
    ) {
        val keys = crate.requiredKeys
        if (keys <= 0) return
        try {
            val asVirtual = when (keyType) {
                KeyType.Virtual -> keys
                KeyType.Physical -> keys - try {
                    keyService.givePhysicalKeys(player, crate, keys)
                } catch (_: EntityUnavailableException) {
                    0
                } catch (failure: RuntimeException) {
                    LogUtil.error("opening", "Could not give back the physical key of crate ${crate.id} to ${player.name}", failure)
                    0
                }
            }
            if (asVirtual > 0) {
                keyService.giveVirtualKeys(player.uniqueId, crate.id, asVirtual, silent = true)
                if (keyType == KeyType.Physical) {
                    LogUtil.info("Gave ${player.name} $asVirtual virtual key(s) of crate ${crate.id} for physical key(s) that could not be given back")
                }
            }
            if (receiptWritten) {
                storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, "key refunded")
            }
        } catch (failure: Exception) {
            LogUtil.error(
                "opening",
                "Could not refund $keys key(s) of crate ${crate.id} to ${player.name} (${player.uniqueId}); " +
                    "give them back with /slate key give",
                failure,
            )
        }
    }

    /**
     * Whether the balance of [playerId] covers [amount], read through [EconomyProvider.has] on the economy's thread, or
     * null when that thread takes no task or the economy fails to answer, which is logged.
     */
    private suspend fun covers(economy: EconomyProvider, playerId: UUID, amount: BigDecimal): Boolean? =
        onEconomyThreadOrNull(economy, playerId, "check the balance of $playerId") { economy.has(playerId, amount) }

    /**
     * What [call] gives, run on the thread [economy] names for [playerId], or null when that thread takes no task or
     * [call] throws, which is logged with [what].
     */
    private suspend fun <T> onEconomyThreadOrNull(
        economy: EconomyProvider,
        playerId: UUID,
        what: String,
        call: () -> T,
    ): T? = try {
        dispatcher.dispatch(economy.thread(playerId), Supplier { call() }).await()
    } catch (_: RejectedExecutionException) {
        null
    } catch (_: EntityUnavailableException) {
        null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        LogUtil.error("opening", "The economy failed to $what", failure)
        null
    }

    /**
     * Whether [player] skips the animation of [crate]: only when its skip permission is set for the player and
     * granted, so an operator or a default grant does not skip it. Call on the thread that owns [player].
     */
    private fun skipsAnimation(player: org.bukkit.entity.Player, crate: CrateDefinition): Boolean {
        val permission = crate.animation?.skipPermission?.takeIf { it.isNotBlank() } ?: return false
        return player.isPermissionSet(permission) && player.hasPermission(permission)
    }

    /** What [reserve] did: refused the opening with [Refused.failure], or consumed its key and charged its cost. */
    private sealed interface KeyGate {
        data class Refused(val failure: OpeningResult.Failure) : KeyGate

        data class Consumed(val skipAnimation: Boolean) : KeyGate
    }

    /** What [charge] did. Each outcome but [Charged] moved no money, or gave it back, except as [Unknown] tells. */
    private sealed interface Charge {
        /** Every cost was charged. */
        data object Charged : Charge

        /** The economy's thread took no task, so no withdraw ran. */
        data object NotRun : Charge

        /** A cost the economy did not charge, with the costs before it that could not be given back. */
        sealed interface Stopped : Charge {
            val cost: CrateCost.CurrencyCost
            val notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>
        }

        /** The withdraw of [cost] gave [result], which moved no money. */
        data class NotMoved(
            override val cost: CrateCost.CurrencyCost,
            val result: EconomyResult,
            override val notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>,
        ) : Stopped

        /** The economy refused the amount of [cost] with [failure], before any money moved. */
        data class Refused(
            override val cost: CrateCost.CurrencyCost,
            val failure: IllegalArgumentException,
            override val notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>,
        ) : Stopped

        /** The withdraw of [cost] threw [failure] before it started, so no money moved. */
        data class Failed(
            override val cost: CrateCost.CurrencyCost,
            val failure: Throwable,
            override val notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>,
        ) : Stopped

        /** The withdraw of [cost] threw [failure] after it started, so its money may have moved. */
        data class Unknown(
            override val cost: CrateCost.CurrencyCost,
            val failure: Throwable,
            override val notGivenBack: List<Pair<CrateCost.CurrencyCost, String>>,
        ) : Stopped
    }

    /**
     * Delivers the selected prize of [session] in the order of its plan in [delivery]: its items on the player's
     * thread, then its currency grants once on the economy's thread without being cancellable, then its messages and
     * its reward commands on the player's thread. Each step ends in [delivery] as:
     * - an item: confirmed as far as it fits in the inventory, with only its leftover pending; pending in full when it
     *   cannot be built; attempted, and never queued, when adding it to the inventory throws;
     * - a grant: confirmed, or failed and logged for staff to pay by hand, since a claim pays no grant;
     * - the messages: confirmed, or failed when sending them threw;
     * - the commands: run in order up to the first that does not run, which is pending with every command after it. A
     *   command that throws stays attempted and is never run again, since it may have taken effect.
     *
     * When the player's thread takes no task, or the opening is cancelled before a player step starts, the items,
     * messages or commands of that step are pending. A step that succeeded is never queued again.
     */
    private suspend fun deliverPrize(session: OpeningSession, operationId: String, delivery: DeliveryLog) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        val player = session.player
        val where = "prize '${prize.id}' of crate '${session.crate.id}' to ${player.name}"
        if (prize.items.isNotEmpty()) {
            val owed = prize.items.indices.associateWith<Int, Int?> { null }
            runCatching { dispatcher.runForPlayer(player) { PrizeDelivery.giveItems(player, prize, owed) } }
                .onSuccess { outcomes -> outcomes.forEach { (index, outcome) -> settleItem(delivery, where, index, outcome) } }
                .onFailure { failure ->
                    delivery.itemsNotGiven("items not given: ${notRunReason(failure)}")
                    logNotRun(failure, "the items of $where")
                }
        }
        withContext(NonCancellable) { depositGrants(session, prize, operationId, delivery) }
        if (prize.messages.isEmpty() && prize.commands.isEmpty()) return
        runCatching {
            dispatcher.runForPlayer(player) {
                val messageFailure = if (prize.messages.isEmpty()) null else runCatching { sendMessages(session, prize) }.exceptionOrNull()
                messageFailure to PrizeDelivery.runCommands(player, prize, prize.commands.indices.toList())
            }
        }.onSuccess { (messageFailure, outcomes) ->
            if (messageFailure == null) {
                delivery.messagesSent()
            } else {
                delivery.messagesFailed("messages not sent")
                LogUtil.error("opening", "Could not send the messages of $where", messageFailure)
            }
            settleCommands(delivery, where, prize, outcomes)
        }.onFailure { failure ->
            delivery.messagesNotSent("messages not sent: ${notRunReason(failure)}")
            delivery.commandsNotRun(from = 0)
            logNotRun(failure, "the messages and commands of $where")
        }
    }

    /**
     * Settles the prize of [session], whose player quit or was kicked during the animation, in [delivery] without
     * reaching the player: its items, messages and reward commands are pending, and its currency grants are paid once
     * on the economy's thread without being cancellable, as [deliverPrize] pays them.
     */
    private suspend fun keepForPlayerWhoLeft(session: OpeningSession, operationId: String, delivery: DeliveryLog) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        if (prize.items.isNotEmpty()) delivery.itemsNotGiven(PLAYER_LEFT_REASON)
        withContext(NonCancellable) { depositGrants(session, prize, operationId, delivery) }
        delivery.messagesNotSent(PLAYER_LEFT_REASON)
        delivery.commandsNotRun(from = 0)
        LogUtil.warn(
            "${session.player.name} left during the opening of crate '${session.crate.id}'; the items, messages and " +
                "commands of prize '${prize.id}' are queued pending",
        )
    }

    /**
     * What a pending prize of [prize] gives for the parts [owed], taken from [prize] now so that a later edit or
     * removal of the prize does not change it: each owed item as one encoded unit and the number owed, and the text of
     * each owed reward command. An item with an encoded unit in [leftovers], the part of it that did not fit the
     * inventory, keeps that unit, and an item in [unbuilt], which the delivery could not build, keeps its definition,
     * which the claim builds. The other owed items are built on the global region thread and encoded there. An item
     * that does not build or encode there, or every one of them when that thread does not build them within
     * [SNAPSHOT_WAIT_MILLIS], keeps its definition. Call without being cancellable.
     */
    private suspend fun snapshot(
        prize: Prize,
        owed: PendingParts,
        leftovers: Map<Int, String>,
        unbuilt: Set<Int>,
    ): PrizeSnapshot {
        val toBuild = owed.items.filterKeys { it !in leftovers && it !in unbuilt }
        val built = if (toBuild.isEmpty()) {
            emptyMap()
        } else {
            withTimeoutOrNull(SNAPSHOT_WAIT_MILLIS) {
                runCatching {
                    dispatcher.dispatch(ThreadTag.GLOBAL, Supplier { PrizeDelivery.snapshotItems(prize, toBuild) }).await()
                }.getOrNull()
            } ?: run {
                LogUtil.warn(
                    "The global region thread did not build the pending items of prize '${prize.id}'; their " +
                        "definitions are kept pending and built when they are claimed",
                )
                emptyMap()
            }
        }
        val items = owed.items.toSortedMap().mapNotNull { (index, amount) ->
            val leftover = leftovers[index]
            if (leftover != null && amount != null) {
                SnapshotItem.Stack(leftover, amount)
            } else {
                built[index] ?: prize.items.getOrNull(index)?.let { SnapshotItem.Unbuilt(it, amount) }
            }
        }
        return PrizeSnapshot(items, owed.commands.mapNotNull { prize.commands.getOrNull(it) })
    }

    private fun settleItem(delivery: DeliveryLog, where: String, index: Int, outcome: ItemOutcome) {
        when (outcome) {
            is ItemOutcome.Placed -> {
                delivery.itemPlaced(index, outcome.given, outcome.left, outcome.leftover)
                if (outcome.left > 0) {
                    LogUtil.warn("Inventory full while delivering $where; ${outcome.left} of item ${index + 1} queued pending")
                }
            }

            is ItemOutcome.Invalid -> {
                delivery.itemNotGiven(index, "item ${index + 1} invalid")
                LogUtil.error("opening", "Could not build item ${index + 1} of $where; queued pending", outcome.failure)
            }

            is ItemOutcome.Unknown -> {
                delivery.problem("item ${index + 1} outcome unknown")
                LogUtil.error(
                    "opening",
                    "Adding item ${index + 1} of $where to the inventory failed, so how much of it was given is not " +
                        "known; it is not queued pending. Check the inventory of the player",
                    outcome.failure,
                )
            }
        }
    }

    /** Settles the reward commands of [prize] from [outcomes], those that started in order, in [delivery]. */
    private fun settleCommands(delivery: DeliveryLog, where: String, prize: Prize, outcomes: List<CommandOutcome>) {
        outcomes.forEachIndexed { index, outcome ->
            val command = prize.commands[index]
            when (outcome) {
                CommandOutcome.Ran -> delivery.commandRan(index)

                CommandOutcome.NotRun -> LogUtil.error(
                    "opening",
                    "Reward command ${index + 1} of $where did not run; it and the commands after it are queued pending",
                    IllegalStateException("Command delivery failed for '$command'"),
                )

                is CommandOutcome.Unknown -> {
                    delivery.problem("command ${index + 1} outcome unknown")
                    LogUtil.error(
                        "opening",
                        "Reward command ${index + 1} of $where threw, so whether it took effect is not known; it is " +
                            "not run again",
                        outcome.failure,
                    )
                }
            }
        }
        val stopped = outcomes.lastOrNull()
        val firstNotStarted = if (stopped is CommandOutcome.NotRun) outcomes.lastIndex else outcomes.size
        if (firstNotStarted < prize.commands.size) {
            delivery.commandsNotRun(from = firstNotStarted)
        }
    }

    /** Why a player's step of a delivery did not run, from the [failure] that stopped it. */
    private fun notRunReason(failure: Throwable): String = when (failure) {
        is EntityUnavailableException -> "player unavailable"
        is CancellationException -> "opening cancelled"
        else -> "delivery failed"
    }

    /** Logs [failure], which kept a player's step of the delivery of [what] from running, as that step is queued. */
    private fun logNotRun(failure: Throwable, what: String) {
        when (failure) {
            is EntityUnavailableException -> LogUtil.warn("Player thread unavailable while delivering $what; queued pending")
            is CancellationException -> LogUtil.warn("Delivery cancelled for $what; queued pending")
            else -> LogUtil.error("opening", "Failed to deliver $what; queued pending", failure)
        }
    }

    /** Sends the messages of [prize] to the player of [session]. Call on the player's thread. */
    private fun sendMessages(session: OpeningSession, prize: Prize) {
        for (rendered in renderMessages(session.crate.id, prize)) {
            so.alaz.slate.api.SlateAPI.messages()?.sendTemplate(session.player, rendered)
        }
    }

    /**
     * The messages of [prize] of the crate [crateId], with the chance variables of the crate, the prize and its tier
     * filled in.
     */
    private fun renderMessages(crateId: String, prize: Prize): List<String> = prize.messages.map { message ->
        val variables = ProbabilityVariableService.crateVariables(crateId) +
            ProbabilityVariableService.rewardVariables(crateId, prize.id) +
            (prize.tier?.let { ProbabilityVariableService.tierVariables(crateId, it) } ?: emptyMap())
        ProbabilityVariableService.render(message, variables)
    }

    /**
     * Deposits the currency grants of [prize] through the Vault economy, in one task on the economy's thread. Every
     * grant is tried, and each is confirmed or failed in [delivery]. Each grant not paid, because no economy is
     * registered with Vault, the economy's thread takes no task or the deposit is not paid, is logged as an error with
     * the player and the amount, and the grants not paid are reported together.
     */
    private suspend fun depositGrants(session: OpeningSession, prize: Prize, operationId: String, delivery: DeliveryLog) {
        val grants = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>()
        if (grants.isEmpty()) return
        val player = session.player
        val economy = economy()
        val unpaid = if (economy == null) {
            grants.map { it to "no economy is registered with Vault" }
        } else {
            try {
                dispatcher.dispatch(economy.thread(player.uniqueId), Supplier { pay(economy, player.uniqueId, grants) }).await()
            } catch (_: RejectedExecutionException) {
                grants.map { it to "the economy's thread took no task" }
            } catch (_: EntityUnavailableException) {
                grants.map { it to "the economy's thread took no task" }
            }
        }
        grants.forEachIndexed { index, grant -> delivery.grantSettled(index, paid = unpaid.none { it.first === grant }) }
        if (unpaid.isEmpty()) {
            afterConsume(operationId, "record the deposit of the grants of prize ${prize.id}") {
                storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_reward_deposit success count=${grants.size}")
            }
            return
        }
        val where = "prize ${prize.id} of crate ${session.crate.id}"
        unpaid.forEach { (grant, reason) ->
            LogUtil.error(
                "Could not pay ${grant.amount.toPlainString()} at ${grant.setting} of $where to ${player.name} " +
                    "(${player.uniqueId}): $reason. Pay it by hand",
            )
        }
        delivery.problem("currency grants not paid")
        LogUtil.error(
            "opening",
            "Currency grants of $where were not paid to ${player.name}",
            IllegalStateException("Currency reward grants not paid for $where: ${unpaid.joinToString(", ") { it.first.setting }}"),
        )
    }

    /** Deposits each of [grants] to [playerId], and gives the ones not paid with the reason. Runs on the economy's thread. */
    private fun pay(
        economy: EconomyProvider,
        playerId: UUID,
        grants: List<PrizeGrant.CurrencyGrant>,
    ): List<Pair<PrizeGrant.CurrencyGrant, String>> = grants.mapNotNull { grant ->
        val reason = try {
            val result = economy.deposit(playerId, grant.amount)
            if (result.moved()) null else "${result.status()} ${result.message().orEmpty()}".trim()
        } catch (failure: Exception) {
            "${failure.javaClass.simpleName}: ${failure.message}"
        } catch (failure: LinkageError) {
            "${failure.javaClass.simpleName}: ${failure.message}"
        }
        reason?.let { grant to it }
    }

    /** Calls [event] on the player's thread. Returns false, without calling it, when that thread takes no task. */
    private suspend fun fireForPlayer(player: org.bukkit.entity.Player, event: Event): Boolean =
        try {
            dispatcher.runForPlayer(player) { Bukkit.getPluginManager().callEvent(event) }
            true
        } catch (_: EntityUnavailableException) {
            false
        }

    /** Marks the receipt [operationId], written when the key was consumed, failed with [message]. */
    private suspend fun failOperation(operationId: String, message: String) {
        storageService.updateOpenOperation(
            operationId = operationId,
            state = OpenOperationState.FAILED,
            errorMessage = message,
        )
        storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, message)
    }

    /** Writes the receipt of [operation], refused before its key was consumed, as failed with [message]. */
    private suspend fun refuse(operation: ReceiptDraft, message: String) {
        storageService.recordOpenOperation(
            operation.create(OpenOperationState.FAILED, message, keysDebited = 0, errorMessage = message),
            debitVirtualKeys = false,
        )
    }

    /**
     * The receipt of one opening before it is written: the UUID [operationId] it is stored under, the request id
     * [requestId] and the limits the opening counted against, which [reserve] sets.
     */
    private class ReceiptDraft(
        val operationId: String,
        val requestId: String,
        val player: org.bukkit.entity.Player,
        val crate: CrateDefinition,
        val keyType: KeyType,
    ) {
        var limitReservations: List<LimitReservation> = emptyList()

        fun create(
            state: OpenOperationState,
            step: String,
            keysDebited: Int,
            errorMessage: String? = null,
        ) = OpenOperationCreate(
            operationId = operationId,
            requestId = requestId,
            uuid = player.uniqueId,
            playerName = player.name.take(MAX_PLAYER_NAME),
            crateId = crate.id,
            keyType = keyType,
            contentHash = crate.contentHash,
            selectorVersion = ProbabilityEngine.SELECTOR_VERSION,
            keysDebited = keysDebited,
            limitReservations = limitReservations,
            state = state,
            step = step,
            errorMessage = errorMessage,
        )
    }

    /**
     * The delivery plan of [prize] and how far each step got. The plan runs its items, then each currency grant, then
     * its messages, then each reward command, and [steps] lists them in that order, each starting
     * [DeliveryStepStatus.ATTEMPTED]. An item given in part is listed as a confirmed step for what was given and a
     * pending step for its leftover. May be changed and read from any thread.
     */
    private class DeliveryLog(private val prize: Prize) {
        private val itemNames = prize.items.mapIndexed { index, item -> "item ${index + 1}: ${PrizeDelivery.describe(item)}" }
        private val items = MutableList(prize.items.size) { ItemStep(DeliveryStepStatus.ATTEMPTED) }
        private val grantAmounts = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>().map { it.amount.toPlainString() }
        private val grants = MutableList(grantAmounts.size) { DeliveryStepStatus.ATTEMPTED }
        private var messages = if (prize.messages.isEmpty()) null else DeliveryStepStatus.ATTEMPTED
        private val commands = MutableList(prize.commands.size) { DeliveryStepStatus.ATTEMPTED }
        private val leftovers = mutableMapOf<Int, String>()
        private val unbuilt = mutableSetOf<Int>()
        private val problems = linkedSetOf<String>()

        @Synchronized
        fun steps(): List<DeliveryStep> = buildList {
            items.forEachIndexed { index, item ->
                val name = itemNames[index]
                when {
                    item.given == null -> add(DeliveryStep(DeliveryStep.ITEM, item.status, name))
                    item.left == 0 -> add(DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "$name x${item.given}"))
                    item.given == 0 -> add(DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "$name x${item.left}"))
                    else -> {
                        add(DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "$name x${item.given}"))
                        add(DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "$name x${item.left}"))
                    }
                }
            }
            grants.forEachIndexed { index, status -> add(DeliveryStep(DeliveryStep.CURRENCY_GRANT, status, grantAmounts[index])) }
            messages?.let { add(DeliveryStep(DeliveryStep.MESSAGES, it, "${prize.messages.size} message(s)")) }
            commands.forEachIndexed { index, status -> add(DeliveryStep(DeliveryStep.COMMAND, status, prize.commands[index])) }
        }

        /** Whether every step is confirmed. */
        @Synchronized
        fun allConfirmed(): Boolean =
            items.all { it.status == DeliveryStepStatus.CONFIRMED } &&
                grants.all { it == DeliveryStepStatus.CONFIRMED } &&
                (messages ?: DeliveryStepStatus.CONFIRMED) == DeliveryStepStatus.CONFIRMED &&
                commands.all { it == DeliveryStepStatus.CONFIRMED }

        /** The items and commands a claim still gives, or null when no step is pending. */
        @Synchronized
        fun pendingParts(): PendingParts? {
            val owedItems = items.withIndex()
                .filter { (_, item) -> item.status == DeliveryStepStatus.PENDING }
                .associate { (index, item) -> index to item.left }
            val owedCommands = commands.indices.filter { commands[it] == DeliveryStepStatus.PENDING }
            return PendingParts(owedItems, owedCommands).takeUnless { it.isEmpty() }
        }

        /** What kept the delivery from completing, for the receipt's error message, or null when nothing did. */
        @Synchronized
        fun problems(): String? = problems.takeIf { it.isNotEmpty() }?.joinToString("; ")?.take(MAX_ERROR_MESSAGE)

        @Synchronized
        fun problem(text: String) {
            problems += text
        }

        /**
         * Item [index] went into the inventory [given] times, and [left] of it did not fit and is pending. [leftover]
         * is one encoded unit of what did not fit, or null when there is none.
         */
        @Synchronized
        fun itemPlaced(index: Int, given: Int, left: Int, leftover: String? = null) {
            val status = if (left > 0) DeliveryStepStatus.PENDING else DeliveryStepStatus.CONFIRMED
            items[index] = ItemStep(status, given, left)
            if (left > 0) problems += "inventory full"
            if (left > 0 && leftover != null) leftovers[index] = leftover
        }

        /** The encoded unit of each pending item that went into the inventory in part, by item index. */
        @Synchronized
        fun leftovers(): Map<Int, String> = leftovers.filterKeys { items[it].status == DeliveryStepStatus.PENDING }

        /** Item [index] could not be built, for [reason], so none of it was given and all of it is pending. */
        @Synchronized
        fun itemNotGiven(index: Int, reason: String) {
            items[index] = ItemStep(DeliveryStepStatus.PENDING)
            unbuilt += index
            problems += reason
        }

        /** The indexes of the items that could not be built. */
        @Synchronized
        fun unbuiltItems(): Set<Int> = unbuilt.toSet()

        /** The items step did not run, for [reason], so every item is pending. */
        @Synchronized
        fun itemsNotGiven(reason: String) {
            items.indices.forEach { items[it] = ItemStep(DeliveryStepStatus.PENDING) }
            problems += reason
        }

        @Synchronized
        fun grantSettled(index: Int, paid: Boolean) {
            grants[index] = if (paid) DeliveryStepStatus.CONFIRMED else DeliveryStepStatus.FAILED
        }

        @Synchronized
        fun messagesSent() {
            if (messages != null) messages = DeliveryStepStatus.CONFIRMED
        }

        /** The messages did not start, for [reason], so they are pending. */
        @Synchronized
        fun messagesNotSent(reason: String) {
            if (messages == null) return
            messages = DeliveryStepStatus.PENDING
            problems += reason
        }

        /** Sending the messages threw, for [reason], so they are failed and never sent again. */
        @Synchronized
        fun messagesFailed(reason: String) {
            if (messages == null) return
            messages = DeliveryStepStatus.FAILED
            problems += reason
        }

        /** Whether the messages are pending. */
        @Synchronized
        fun messagesPending(): Boolean = messages == DeliveryStepStatus.PENDING

        @Synchronized
        fun commandRan(index: Int) {
            commands[index] = DeliveryStepStatus.CONFIRMED
        }

        /** The commands from [from] on did not run and are pending. */
        @Synchronized
        fun commandsNotRun(from: Int) {
            if (from >= commands.size) return
            (from until commands.size).forEach { commands[it] = DeliveryStepStatus.PENDING }
            problems += "commands queued pending"
        }

        /**
         * One item of the plan: its [status], the number [given] that went into the inventory and the number [left]
         * that did not, both null until it is given or when how much was given is not known.
         */
        private data class ItemStep(val status: DeliveryStepStatus, val given: Int? = null, val left: Int? = null)
    }

    private fun List<CrateCost.CurrencyCost>.total(): BigDecimal = fold(BigDecimal.ZERO) { sum, cost -> sum + cost.amount }

    private companion object {
        /** The longest player name a receipt holds. */
        const val MAX_PLAYER_NAME = 64

        /** The longest error message a receipt holds. */
        const val MAX_ERROR_MESSAGE = 512

        /** Why the player steps of a prize did not run when the player quit or was kicked during the animation. */
        const val PLAYER_LEFT_REASON = "player left during the opening"

        /** The receipt step of an opening whose pending prize could not be stored. */
        const val PENDING_NOT_STORED = "pending prize could not be stored, give it by hand"

        /** How long, in milliseconds, [snapshot] waits for the global region thread to build the items of a prize. */
        const val SNAPSHOT_WAIT_MILLIS = 5_000L
    }
}

sealed class OpenPreflightResult {
    data class Ready(
        val requiredKeys: Int,
        val availableKeys: Int,
        val currencyCosts: List<CrateCost.CurrencyCost>,
        val requestedAmount: Int = 1,
    ) : OpenPreflightResult()

    data class Blocked(
        val reason: FailureReason,
        val requiredKeys: Int? = null,
        val availableKeys: Int? = null,
        val cooldownRemainingMillis: Long = 0L,
    ) : OpenPreflightResult()
}

sealed class OpeningResult {
    data class Success(val prizeId: String) : OpeningResult()
    data class Failure(
        val reason: FailureReason,
        val requiredKeys: Int? = null,
        val availableKeys: Int? = null,
    ) : OpeningResult()
}

enum class FailureReason {
    NO_KEY,
    INSUFFICIENT_KEYS,
    ON_COOLDOWN,
    MAX_PULLS_REACHED,
    NOT_ALLOWED_WORLD,
    CRATE_DISABLED,
    CRATE_ARCHIVED,
    CRATE_OUT_OF_SEASON,
    MISSING_PERMISSION,
    REGION_RESTRICTED,
    WORLDGUARD_UNAVAILABLE,
    INSUFFICIENT_CURRENCY,
    CANCELLED_BY_EVENT,

    /** The key was consumed and part of the prize could not be given now; the rest is kept pending for a claim. */
    DELIVERY_FAILED,

    /**
     * The key was consumed and part of the prize may not have been given, but none of it is kept pending: a currency
     * grant was not paid, the messages were not sent, or adding an item or running a command failed in a way that
     * leaves its outcome unknown. Each is logged for staff.
     */
    DELIVERY_INCOMPLETE,

    /** The player's thread took no task: the player is offline, has left and rejoined, or Slate is disabling. */
    PLAYER_UNAVAILABLE,

    /**
     * The cost could not be charged: no economy is registered with Vault, the economy's thread took no task, or the
     * economy refused the withdraw or failed. A key consumed for the opening was refunded, and the costs charged before
     * the one that failed were given back.
     */
    PAYMENT_FAILED,

    /**
     * An opening of the same player and crate was running, so this one did not start: no key was consumed and no
     * currency was charged.
     */
    ALREADY_OPENING,
}
