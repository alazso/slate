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
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.EconomyResult
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.InventoryFit
import so.alaz.taffy.platform.TaskGate

/**
 * Opens crates. The currency costs and grants of a crate move money through [economy], the Vault economy found now, or
 * null when none is. Every balance read, withdraw and deposit runs on the thread [EconomyProvider.thread] names for the
 * player, through [dispatcher]. [crateFile] gives the path of the file a crate was loaded from, for the log.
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
        if (animationConfig?.enabled == true && !skipAnimation) {
            val guiService = so.alaz.slate.api.SlateAPI.guiService()
            if (guiService != null) {
                val decoys = crate.prizes
                    .filter { it.id != prize.id }
                    .shuffled()
                    .take(animationConfig.decoyCount.coerceAtLeast(0))
                runCatching {
                    guiService.playAnimation(player, animationConfig, prize, decoys)
                }.onFailure {
                    if (it !is CancellationException && it !is EntityUnavailableException) {
                        LogUtil.error("opening", "Animation phase failed for crate ${crate.id}", it)
                    }
                }
            }
        }

        val delivery = DeliveryLog(prize)
        withContext(NonCancellable) {
            afterConsume(operation.operationId, "record the delivery steps of prize ${prize.id} as attempted") {
                storageService.updateOpenReceipt(operation.operationId, OpenReceiptUpdate(deliverySteps = delivery.steps()))
            }
        }
        val deliveryFailure = runCatching { deliverPrize(session, operation.operationId, delivery) }.exceptionOrNull()
        if (deliveryFailure != null) {
            // The key is consumed, so the pending prize is recorded also when the opening was cancelled.
            withContext(NonCancellable) {
                storageService.addPendingPrize(player.uniqueId, crate.id, prize.id)
                delivery.queuedPending()
                val queued = "prize '${prize.id}' of crate '${crate.id}' to ${player.name}; queued pending"
                when (deliveryFailure) {
                    is InventoryFullException -> LogUtil.warn("Inventory full while delivering $queued")
                    is EntityUnavailableException -> LogUtil.warn("Player thread unavailable while delivering $queued")
                    is CancellationException -> LogUtil.warn("Delivery cancelled for $queued")
                    else -> LogUtil.error("opening", "Failed to deliver $queued", deliveryFailure)
                }
                storageService.updateOpenOperation(
                    operation.operationId,
                    OpenOperationState.RECOVERABLE,
                    prizeId = prize.id,
                    errorMessage = deliveryFailure.message,
                )
                afterConsume(operation.operationId, "record the delivery steps of prize ${prize.id}") {
                    storageService.updateOpenReceipt(operation.operationId, OpenReceiptUpdate(deliverySteps = delivery.steps()))
                }
                storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.RECOVERABLE, "delivery failed, queued pending")
            }
            completed.increment()
            return OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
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
     * Gives the items, runs the commands and sends the messages of the selected prize on the player's thread, a step
     * skipped for a prize that has none of them, then deposits its currency grants once, without being cancellable.
     * The player's step gives no item and runs no command unless every item stack of the prize fits in the player's
     * inventory. Each step done is confirmed in [delivery], and each grant not paid is failed there.
     *
     * The grants are deposited also when the player's step fails, whatever the reason: the player's thread took no
     * task ([EntityUnavailableException]), the opening was cancelled before the step ran ([CancellationException]), the
     * item stacks do not all fit ([InventoryFullException]), a reward command failed or a prize item is invalid. The
     * prize is then kept pending, and claiming it gives its items and runs its commands only, so its grants are paid
     * here or not at all. The player's step failure is rethrown after the deposits. When a deposit fails, its failure is
     * thrown instead, with the player's step failure added to it as suppressed.
     */
    private suspend fun deliverPrize(session: OpeningSession, operationId: String, delivery: DeliveryLog) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        val playerStepFailure = if (prize.items.isEmpty() && prize.commands.isEmpty() && prize.messages.isEmpty()) {
            null
        } else {
            runCatching { deliverOnPlayerThread(session, prize, delivery) }.exceptionOrNull()
        }
        try {
            withContext(NonCancellable) { depositGrants(session, prize, operationId, delivery) }
        } catch (grantFailure: Throwable) {
            playerStepFailure?.let(grantFailure::addSuppressed)
            throw grantFailure
        }
        if (playerStepFailure != null) {
            throw playerStepFailure
        }
    }

    private suspend fun deliverOnPlayerThread(session: OpeningSession, prize: Prize, delivery: DeliveryLog) {
        dispatcher.runForPlayer(session.player) {
            val rewardStacks = prize.items.flatMap { prizeItem ->
                ItemUtil.expandPrizeItem(prizeItem, prize.id)
            }
            if (rewardStacks.isNotEmpty()) {
                val inventory = session.player.inventory
                if (!InventoryFit.fits(inventory.storageContents, inventory.maxStackSize, rewardStacks)) {
                    throw InventoryFullException(prize.id)
                }
                val overflow = inventory.addItem(*rewardStacks.toTypedArray())
                if (overflow.isNotEmpty()) {
                    throw InventoryFullException(prize.id)
                }
            }
            delivery.confirmItems()
            prize.commands.forEachIndexed { index, cmd ->
                val prepared = cmd.replace("%player%", session.player.name)
                val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), prepared)
                if (!ok) {
                    throw IllegalStateException("Command delivery failed for '$cmd'")
                }
                delivery.confirmCommand(index)
            }
            for (message in prize.messages) {
                val variables = ProbabilityVariableService.crateVariables(session.crate.id) +
                    ProbabilityVariableService.rewardVariables(session.crate.id, prize.id) +
                    (prize.tier?.let { ProbabilityVariableService.tierVariables(session.crate.id, it) } ?: emptyMap())
                val rendered = ProbabilityVariableService.render(message, variables)
                so.alaz.slate.api.SlateAPI.messages()?.sendTemplate(session.player, rendered)
            }
            delivery.confirmMessages()
        }
    }

    /**
     * Deposits the currency grants of [prize] through the Vault economy, in one task on the economy's thread. Every
     * grant is tried, and each is confirmed or failed in [delivery]. Throws [IllegalStateException] naming the grants
     * that were not paid, each also logged as an error with the player and the amount, when no economy is registered
     * with Vault, the economy's thread takes no task or a deposit is not paid.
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
        grants.forEachIndexed { index, grant -> delivery.settleGrant(index, paid = unpaid.none { it.first === grant }) }
        if (unpaid.isEmpty()) {
            storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_reward_deposit success count=${grants.size}")
            return
        }
        val where = "prize ${prize.id} of crate ${session.crate.id}"
        unpaid.forEach { (grant, reason) ->
            LogUtil.error(
                "Could not pay ${grant.amount.toPlainString()} at ${grant.setting} of $where to ${player.name} " +
                    "(${player.uniqueId}): $reason. Pay it by hand",
            )
        }
        error("Currency reward grants not paid for $where: ${unpaid.joinToString(", ") { it.first.setting }}")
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
     * The delivery steps of [prize], in the order the opening runs them: its items, each reward command, its messages
     * and each currency grant. Each starts [DeliveryStepStatus.ATTEMPTED]. A step is changed on the thread that runs it
     * and [steps] is read once that thread's task has completed.
     */
    private class DeliveryLog(prize: Prize) {
        private val steps = mutableListOf<DeliveryStep>()
        private val items = if (prize.items.isEmpty()) -1 else add(DeliveryStep.ITEMS, "${prize.items.size} item(s)")
        private val commands = prize.commands.map { add(DeliveryStep.COMMAND, it) }
        private val messages = if (prize.messages.isEmpty()) -1 else add(DeliveryStep.MESSAGES, "${prize.messages.size} message(s)")
        private val grants = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>()
            .map { add(DeliveryStep.CURRENCY_GRANT, it.amount.toPlainString()) }
        private val playerSteps = listOf(items, messages).filter { it >= 0 } + commands

        @Synchronized
        fun steps(): List<DeliveryStep> = steps.toList()

        fun confirmItems() = set(items, DeliveryStepStatus.CONFIRMED)

        fun confirmCommand(index: Int) = set(commands[index], DeliveryStepStatus.CONFIRMED)

        fun confirmMessages() = set(messages, DeliveryStepStatus.CONFIRMED)

        fun settleGrant(index: Int, paid: Boolean) =
            set(grants[index], if (paid) DeliveryStepStatus.CONFIRMED else DeliveryStepStatus.FAILED)

        /**
         * Marks the items and commands not confirmed as [DeliveryStepStatus.PENDING], since a claim of the pending prize
         * gives them, and messages not confirmed as [DeliveryStepStatus.FAILED], since a claim sends none.
         */
        @Synchronized
        fun queuedPending() {
            playerSteps.filter { steps[it].status != DeliveryStepStatus.CONFIRMED }.forEach { index ->
                val status = if (index == messages) DeliveryStepStatus.FAILED else DeliveryStepStatus.PENDING
                steps[index] = steps[index].copy(status = status)
            }
        }

        private fun add(type: String, detail: String): Int {
            steps += DeliveryStep(type, DeliveryStepStatus.ATTEMPTED, detail)
            return steps.lastIndex
        }

        @Synchronized
        private fun set(index: Int, status: DeliveryStepStatus) {
            if (index >= 0) steps[index] = steps[index].copy(status = status)
        }
    }

    private fun List<CrateCost.CurrencyCost>.total(): BigDecimal = fold(BigDecimal.ZERO) { sum, cost -> sum + cost.amount }

    private companion object {
        /** The longest player name a receipt holds. */
        const val MAX_PLAYER_NAME = 64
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
    DELIVERY_FAILED,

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
