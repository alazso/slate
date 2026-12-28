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
import kotlinx.coroutines.isActive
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
import so.alaz.slate.storage.OpenLogEntry
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.OpenOperationUnknownException
import so.alaz.slate.storage.OpenReceiptUpdate
import so.alaz.slate.storage.OpenTransition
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
 * [animator] shows the animation of an opening, or is null when none can be shown. Each receipt records [serverId],
 * the [so.alaz.slate.storage.ServerIdentity.serverId] of this server, so its startup recovery ends the openings this
 * server left unfinished; startup recovery never ends a receipt written with a null [serverId].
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
    private val serverId: String? = null,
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
     * Bounded by `cap` so callers can stop at the server-wide `max-bulk-open-amount`.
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
     * messages, broadcast and reward commands are kept pending for a claim, its currency grants are paid, and the
     * receipt records each step so. The opening then fails with [FailureReason.DELIVERY_FAILED], or with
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
                OpenOperationState.UNKNOWN -> OpeningResult.Failure(FailureReason.DELIVERY_INCOMPLETE)
                OpenOperationState.FAILED -> OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT)
                OpenOperationState.CREATED,
                OpenOperationState.KEY_CONSUMED,
                OpenOperationState.CHARGING,
                OpenOperationState.PRIZE_SELECTED,
                OpenOperationState.REFUNDING,
                -> OpeningResult.Failure(FailureReason.ALREADY_OPENING)
            }
        }
        val operation = ReceiptDraft(
            operationId = UUID.randomUUID().toString(),
            requestId = request,
            player = player,
            crate = crate,
            keyType = keyType,
            serverId = serverId,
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
        val prize = withContext(NonCancellable) { selectAfterConsume(operation) }
            .getOrElse { return OpeningResult.Failure(FailureReason.DELIVERY_FAILED) }
        session.selectedPrize = prize

        if (prize == null) {
            withContext(NonCancellable) {
                if (writeCooldown) {
                    setCooldownNow(player.uniqueId, crate)
                }
                receiptWrite(operation.operationId, "record the empty roll") {
                    storageService.advanceOpenOperation(
                        operation.operationId,
                        SELECTED,
                        OpenTransition(OpenOperationState.DELIVERED, "empty roll delivered", prizeId = EMPTY_PRIZE),
                    )
                }
            }
            completed.increment()
            fireForPlayer(player, CrateOpenPostEvent(player, crate))
            return OpeningResult.Success(EMPTY_PRIZE)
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
                    animator.playAnimation(player, crate.id, animationConfig, prize, decoys)
                }.onFailure {
                    if (it !is CancellationException && it !is EntityUnavailableException) {
                        LogUtil.error("opening", "Animation phase failed for crate ${crate.id}", it)
                    }
                }.getOrDefault(AnimationEnd.FINISHED)
            }
        }
        val playerLeft = animationEnd == AnimationEnd.PLAYER_LEFT

        val delivery = DeliveryLog(prize)
        val steps = StepRecorder(operation.operationId, delivery)
        if (playerLeft) {
            keepForPlayerWhoLeft(session, steps)
        } else {
            deliverPrize(session, steps)
        }
        if (steps.stopped) {
            completed.increment()
            return OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
        }
        if (delivery.grantsPlanned()) {
            // A claim pays no grant, so the receipt stays selected for startup recovery to pay the grants that never
            // started and to keep pending the parts that did not run.
            withContext(NonCancellable) { steps.done("the delivery of prize ${prize.id}") }
            completed.increment()
            return OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
        }
        if (!delivery.allConfirmed()) {
            // The key is consumed, so what is left of the prize is recorded also when the opening was cancelled.
            val remaining = delivery.pendingParts()
            val messagesOwed = delivery.messagesPending()
            val broadcastOwed = delivery.broadcastPending()
            val queued = remaining != null || messagesOwed || broadcastOwed
            var kept = queued
            withContext(NonCancellable) {
                val snapshot = if (queued) {
                    snapshot(prize, remaining ?: PendingParts(), delivery.leftovers(), delivery.unbuiltItems()).copy(
                        messages = if (messagesOwed) renderMessages(crate.id, prize) else emptyList(),
                        broadcast = if (broadcastOwed) renderBroadcast(crate.id, prize) else null,
                    )
                } else {
                    null
                }
                val step = when {
                    playerLeft && queued -> "$PLAYER_LEFT_REASON, prize queued pending"
                    playerLeft -> PLAYER_LEFT_REASON
                    queued -> "delivery incomplete, rest queued pending"
                    else -> "delivery incomplete"
                }
                // The receipt, its delivery steps and the pending prize are written in one transaction, so startup
                // recovery never queues a part this opening queued.
                val written = receiptWrite(operation.operationId, "record the incomplete delivery of prize ${prize.id}") {
                    storageService.advanceOpenOperation(
                        operation.operationId,
                        SELECTED,
                        OpenTransition(
                            OpenOperationState.RECOVERABLE,
                            step,
                            prizeId = prize.id,
                            errorMessage = delivery.problems(),
                            update = OpenReceiptUpdate(deliverySteps = delivery.steps()),
                            pending = snapshot,
                        ),
                    )
                }
                if (written != ReceiptWrite.Written && snapshot != null) {
                    kept = false
                    LogUtil.error(
                        "Could not keep prize '${prize.id}' of crate '${crate.id}' pending for ${player.name} " +
                            "(${player.uniqueId}), open operation ${operation.operationId}, which owes " +
                            "${SnapshotJson.write(snapshot)}. The next startup keeps pending the parts the receipt " +
                            "records as not started, and /slate audit lists the parts that started",
                    )
                }
            }
            completed.increment()
            return OpeningResult.Failure(
                if (kept) FailureReason.DELIVERY_FAILED else FailureReason.DELIVERY_INCOMPLETE,
            )
        }

        // The prize was given, so the opening is recorded as delivered also when it was cancelled meanwhile.
        withContext(NonCancellable) {
            if (writeCooldown) {
                setCooldownNow(player.uniqueId, crate)
            }
            receiptWrite(operation.operationId, "record the delivery of prize ${prize.id}") {
                storageService.advanceOpenOperation(
                    operation.operationId,
                    SELECTED,
                    OpenTransition(
                        OpenOperationState.DELIVERED,
                        "prize delivered",
                        prizeId = prize.id,
                        update = OpenReceiptUpdate(deliverySteps = delivery.steps()),
                    ),
                )
            }
        }
        completed.increment()
        fireForPlayer(player, CrateOpenPostEvent(player, crate))
        fireForPlayer(player, CratePrizeWinEvent(player, crate, prize))
        return OpeningResult.Success(prize.id)
    }

    /**
     * Fires the [KeyConsumeEvent], counts the pity of a crate with pity enabled and selects the prize of the opening
     * [operation], whose key is consumed and whose cost is charged. The selection is recorded in one transaction with
     * the pity count before and after the opening, the seed, the first number drawn, the chance of the outcome, what
     * the prize gives, its delivery steps as [DeliveryStepStatus.PLANNED] and its open log row, which counts it toward
     * max pulls at once and is listed in the open history once the receipt leaves [OpenOperationState.PRIZE_SELECTED],
     * so the prize is not shown before its delivery ends. A crate without pity enabled reads and writes no pity count.
     * A prize of the guaranteed tier resets the count once the selection is recorded. Call without being cancellable.
     *
     * A pity count that cannot be read or written is logged, and the prize is selected without pity. A selection that
     * throws, or one that cannot be recorded, refunds the key and cost through [refundKey] and gives a failed
     * [Result]; one whose receipt was moved on by startup recovery, or whose write has an unknown outcome, gives a
     * failed [Result] and refunds nothing, since startup recovery ends it. The pity count is written in its own
     * transaction before the selection, so an opening refunded after it, here or by startup recovery, keeps the count.
     */
    private suspend fun selectAfterConsume(operation: ReceiptDraft): Result<Prize?> {
        val player = operation.player
        val crate = operation.crate
        val operationId = operation.operationId
        fireForPlayer(player, KeyConsumeEvent(player, crate, operation.keyType))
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
                    "${taken(crate)}; the key and cost are refunded",
                failure,
            )
            refundKey(operation, OpenOperationState.KEY_CONSUMED, "prize selection failed")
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
            deliverySteps = selected?.let { DeliveryLog(it).steps() },
            prizeSnapshot = selected?.let { prizeSnapshot(crate.id, it) },
        )
        val recorded = receiptWrite(operationId, "record the selected prize") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(
                    OpenOperationState.PRIZE_SELECTED,
                    "prize selected",
                    prizeId = selected?.id ?: EMPTY_PRIZE,
                    update = receipt,
                    openLog = OpenLogEntry(selected?.id ?: EMPTY_PRIZE, selected?.name ?: EMPTY_PRIZE_NAME, operation.keyType),
                ),
            )
        }
        when (recorded) {
            ReceiptWrite.Written -> Unit
            is ReceiptWrite.NotWritten -> {
                refundKey(operation, OpenOperationState.KEY_CONSUMED, "prize selection not recorded")
                return Result.failure(recorded.failure)
            }
            is ReceiptWrite.Moved -> return Result.failure(recorded.failure)
            is ReceiptWrite.Unknown -> return Result.failure(recorded.failure)
        }
        if (resetsPity) {
            afterConsume(operationId, "reset the pity of crate ${crate.id} for ${player.name}") {
                pityTracker.reset(player.uniqueId, crate.id)
            }
        }
        return Result.success(selected)
    }

    /**
     * What [prize] of the crate [crateId] gives, for the receipt: each item as its definition, the reward commands, and
     * the messages and broadcast as [renderMessages] and [renderBroadcast] render them. Startup recovery keeps pending
     * from it the parts whose delivery never started.
     */
    private fun prizeSnapshot(crateId: String, prize: Prize): PrizeSnapshot = PrizeSnapshot(
        items = prize.items.map { SnapshotItem.Unbuilt(it) },
        commands = prize.commands,
        messages = renderMessages(crateId, prize),
        broadcast = renderBroadcast(crateId, prize),
    )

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
     * a debit never commits without its receipt. For a physical key the receipt is first written in state
     * [OpenOperationState.CREATED] with the step `physical key removal started`; the key is then removed from the
     * player's inventory on the player's thread, the player's data is saved with `Player#saveData`, and only then does
     * the receipt move to [OpenOperationState.KEY_CONSUMED]. Before the withdraw the receipt moves to
     * [OpenOperationState.CHARGING], and back to [OpenOperationState.KEY_CONSUMED] with the amount charged once every
     * cost is charged, so startup recovery never refunds a withdraw it cannot know the outcome of.
     *
     * Throws [EntityUnavailableException], with no key consumed, when the player's thread takes no task for a physical
     * key. Each place the opening can stop from the consume on leaves:
     * - the key not consumed: nothing taken, and a failed receipt;
     * - the receipt of a key not written, because storage failed: nothing taken, and the failure thrown;
     * - the removal of a physical key not recorded as done, because storage failed: the key refunded through
     *   [refundKey] and the failure thrown;
     * - the economy's thread taking no task, because Slate is disabling: no money moved, the key refunded and the
     *   operation failed;
     * - a withdraw that is not [EconomyResult.moved], or that throws before it started, an [IllegalArgumentException]
     *   for an amount the economy cannot take included: the costs charged before it given back, the key refunded and
     *   the operation failed, with the crate file and the setting of the amount logged;
     * - a withdraw that throws after it started, whose money may have moved: the same, with an error logged that asks
     *   staff to check the player's balance;
     * - every cost charged: the operation continues with the key consumed and the money taken, and the total charged
     *   on the receipt; when that cannot be recorded, the money and the key are refunded and the operation fails;
     * - a receipt that startup recovery moved on, or whose write has an unknown outcome: the opening stops, and the
     *   failure is thrown for a key that was being consumed, so nothing is refunded twice.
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

            KeyType.Physical -> removePhysicalKey(operation)
        }
        if (!recorded) {
            if (keyType == KeyType.Virtual) refuse(operation, "key consume failed")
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
        val started = receiptWrite(operationId, "record the start of the withdraw of the cost of crate ${crate.id}") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(OpenOperationState.KEY_CONSUMED),
                OpenTransition(OpenOperationState.CHARGING, "currency_withdraw started total=${total.toPlainString()}"),
            )
        }
        if (started != ReceiptWrite.Written) {
            if (!started.stops) refundKey(operation, OpenOperationState.KEY_CONSUMED, "currency withdraw not recorded as started")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.PAYMENT_FAILED))
        }
        val charge = try {
            dispatcher.dispatch(economy.thread(player.uniqueId), Supplier { charge(economy, player.uniqueId, costs) }).await()
        } catch (_: RejectedExecutionException) {
            Charge.NotRun
        } catch (_: EntityUnavailableException) {
            Charge.NotRun
        }
        if (charge is Charge.Charged) {
            val charged = receiptWrite(operationId, "record the withdraw of the cost of crate ${crate.id}") {
                storageService.advanceOpenOperation(
                    operationId,
                    setOf(OpenOperationState.CHARGING),
                    OpenTransition(
                        OpenOperationState.KEY_CONSUMED,
                        "currency_withdraw success count=${costs.size}",
                        update = OpenReceiptUpdate(amountCharged = total),
                    ),
                )
            }
            when (charged) {
                ReceiptWrite.Written -> {
                    operation.charged = total
                    return KeyGate.Consumed(skipAnimation)
                }
                is ReceiptWrite.NotWritten -> refundKey(
                    operation,
                    OpenOperationState.CHARGING,
                    "currency withdraw not recorded as done",
                    cost = total,
                )
                is ReceiptWrite.Moved, is ReceiptWrite.Unknown -> Unit
            }
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.PAYMENT_FAILED))
        }

        val where = "crate ${crate.id} (${crateFile(crate.id) ?: "crates/${crate.id}.yml"})"
        if (charge is Charge.Stopped) {
            logGiveBackFailures(player, where, charge.notGivenBack)
        }
        val (reason, message) = when (charge) {
            Charge.Charged -> error("a charged opening is not refunded")
            Charge.NotRun -> {
                LogUtil.warn(
                    "The economy took no task for the cost at ${costs.joinToString { it.setting }} of $where for " +
                        "${player.name}, so no money moved and the key was refunded",
                )
                FailureReason.PAYMENT_FAILED to "currency withdraw not run: the economy's thread took no task"
            }

            is Charge.NotMoved -> {
                val status = charge.result.status()
                LogUtil.warn(
                    "The economy did not take ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of " +
                        "$where from ${player.name}: $status ${charge.result.message().orEmpty()}".trim() + "; the key was refunded",
                )
                val failure = if (status == EconomyResult.Status.INSUFFICIENT) FailureReason.INSUFFICIENT_CURRENCY else FailureReason.PAYMENT_FAILED
                failure to "currency withdraw failed: $status ${charge.result.message().orEmpty()}".trim()
            }

            is Charge.Refused -> {
                LogUtil.warn(
                    "The economy cannot take the amount ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} " +
                        "of $where: ${charge.failure.message}; the key of ${player.name} was refunded",
                )
                FailureReason.PAYMENT_FAILED to "currency withdraw refused the amount at ${charge.cost.setting}"
            }

            is Charge.Failed -> {
                LogUtil.error(
                    "opening",
                    "The withdraw of ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of $where from " +
                        "${player.name} failed before it started, so no money moved; the key was refunded",
                    charge.failure,
                )
                FailureReason.PAYMENT_FAILED to "currency withdraw failed before it started"
            }

            is Charge.Unknown -> {
                LogUtil.error(
                    "opening",
                    "The withdraw of ${charge.cost.amount.toPlainString()} at ${charge.cost.setting} of $where from " +
                        "${player.name} failed after it started, so the money may have moved; the key was refunded. " +
                        "Check the balance of ${player.name}",
                    charge.failure,
                )
                FailureReason.PAYMENT_FAILED to "currency withdraw outcome unknown"
            }
        }
        refundKey(operation, OpenOperationState.CHARGING, message.take(MAX_ERROR_MESSAGE))
        return KeyGate.Refused(OpeningResult.Failure(reason))
    }

    /**
     * Removes the physical key of [operation] from the player's inventory, bracketed by its receipt: the receipt is
     * written in state [OpenOperationState.CREATED] first, the key removed, the player's data saved, and the receipt
     * moved to [OpenOperationState.KEY_CONSUMED]. Returns false, with the receipt failed, when the player holds too few
     * keys. Throws, having removed nothing, when the first write fails or the player's thread takes no task, and
     * throws once the key is refunded when the move to [OpenOperationState.KEY_CONSUMED] fails. When whether the first
     * write was stored is not known, the receipt is moved from [OpenOperationState.CREATED] to
     * [OpenOperationState.FAILED] if it was stored, so startup recovery does not mark it unknown.
     */
    private suspend fun removePhysicalKey(operation: ReceiptDraft): Boolean {
        val player = operation.player
        val crate = operation.crate
        val operationId = operation.operationId
        operation.inserted = true
        try {
            storageService.recordOpenOperation(
                operation.create(OpenOperationState.CREATED, PHYSICAL_REMOVAL_STARTED, keysDebited = crate.requiredKeys),
                debitVirtualKeys = false,
            )
        } catch (unknown: OpenOperationUnknownException) {
            failCreated(operationId, "receipt write of unknown outcome; no physical key removed")
            throw unknown
        }
        val removed = try {
            keyService.consumeKey(player, crate, KeyType.Physical)
        } catch (unavailable: EntityUnavailableException) {
            failCreated(operationId, "player unavailable")
            throw unavailable
        }
        if (!removed) {
            failCreated(operationId, "key consume failed")
            return false
        }
        saveData(player, "removing the key of crate ${crate.id}")
        val consumed = receiptWrite(operationId, "record the removal of the physical key of crate ${crate.id}") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(OpenOperationState.CREATED),
                OpenTransition(OpenOperationState.KEY_CONSUMED, "physical key removed"),
            )
        }
        when (consumed) {
            ReceiptWrite.Written -> return true
            is ReceiptWrite.NotWritten -> {
                refundKey(operation, OpenOperationState.CREATED, "physical key removal not recorded")
                throw consumed.failure
            }
            is ReceiptWrite.Moved -> throw consumed.failure
            is ReceiptWrite.Unknown -> throw consumed.failure
        }
    }

    /** Fails the receipt [operationId], written before a physical key was removed and with none removed, with [message]. */
    private suspend fun failCreated(operationId: String, message: String) {
        receiptWrite(operationId, "record that no physical key was removed") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(OpenOperationState.CREATED),
                OpenTransition(OpenOperationState.FAILED, message, errorMessage = message),
            )
        }
    }

    /**
     * Saves the data of [player] with `Player#saveData` on the player's thread, after [what]. A player whose thread
     * takes no task has left, and the server saved their data when they left. A save that fails is logged.
     */
    private suspend fun saveData(player: org.bukkit.entity.Player, what: String) {
        try {
            dispatcher.runForPlayer(player) { player.saveData() }
        } catch (_: EntityUnavailableException) {
            Unit
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("opening", "Could not save the data of ${player.name} after $what", failure)
        }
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
     * Refunds the key of [operation], whose receipt is in the state [from], and [cost], once. Virtual keys are credited
     * in the transaction that moves the receipt on, as [refundAsVirtualKeys] describes. Physical keys go back into the
     * player's inventory between a move of the receipt to [OpenOperationState.REFUNDING] and one to
     * [OpenOperationState.FAILED], with the player's data saved before the second, which credits a virtual key of the
     * crate for each physical key that does not fit or that the player's thread does not take. The cost is deposited
     * back before that second move. [reason] is the error message of the failed receipt. A refund whose first write
     * fails is logged and left to startup recovery, which ends a receipt still in [from] as [OpenRecovery.recover]
     * describes: from [OpenOperationState.KEY_CONSUMED] it refunds the keys and the cost recorded as charged, from
     * [OpenOperationState.CHARGING] only the keys, and from [OpenOperationState.CREATED] nothing, leaving the receipt
     * to staff. Call without being cancellable.
     */
    private suspend fun refundKey(
        operation: ReceiptDraft,
        from: OpenOperationState,
        reason: String,
        cost: BigDecimal = operation.charged,
    ) {
        val player = operation.player
        val crate = operation.crate
        val operationId = operation.operationId
        val keys = crate.requiredKeys
        val started = if (operation.keyType == KeyType.Virtual || keys <= 0) {
            refundAsVirtualKeys(
                storageService, dispatcher, economy, operationId, player.uniqueId, from, keys.coerceAtLeast(0), cost, reason,
                "key refunded",
            )
        } else {
            refundPhysicalKey(operation, from, reason, cost)
        }
        if (started is ReceiptWrite.NotWritten) {
            val atStartup = when (from) {
                OpenOperationState.KEY_CONSUMED -> "the next startup refunds them and the cost recorded as charged"
                OpenOperationState.CHARGING ->
                    "the next startup refunds them and not the cost, and lists the opening in /slate audit"
                else -> "the next startup refunds nothing and lists the opening in /slate audit for staff to check"
            }
            LogUtil.error(
                "Could not refund $keys key(s) of crate ${crate.id} to ${player.name} (${player.uniqueId}) for open " +
                    "operation $operationId; $atStartup",
            )
        }
    }

    /** The physical part of [refundKey]: gives back the keys of [operation] and [cost] from the state [from]. */
    private suspend fun refundPhysicalKey(
        operation: ReceiptDraft,
        from: OpenOperationState,
        reason: String,
        cost: BigDecimal,
    ): ReceiptWrite {
        val player = operation.player
        val crate = operation.crate
        val operationId = operation.operationId
        val keys = crate.requiredKeys
        val started = receiptWrite(operationId, "start the refund of the physical key") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(from),
                OpenTransition(OpenOperationState.REFUNDING, "key refund started"),
            )
        }
        if (started != ReceiptWrite.Written) return started
        val given = try {
            keyService.givePhysicalKeys(player, crate, keys)
        } catch (_: EntityUnavailableException) {
            0
        } catch (failure: RuntimeException) {
            LogUtil.error("opening", "Could not give back the physical key of crate ${crate.id} to ${player.name}", failure)
            0
        }
        if (given > 0) saveData(player, "giving back the key of crate ${crate.id}")
        val asVirtual = keys - given
        if (asVirtual > 0) {
            LogUtil.info("Gave ${player.name} $asVirtual virtual key(s) of crate ${crate.id} for physical key(s) that could not be given back")
        }
        val notMoved = if (cost.signum() > 0) depositOnEconomyThread(dispatcher, economy(), player.uniqueId, cost) else null
        if (notMoved != null) {
            LogUtil.error(
                "Could not refund the cost ${cost.toPlainString()} of crate ${crate.id} to ${player.name} " +
                    "(${player.uniqueId}): $notMoved. Pay it back by hand",
            )
        }
        receiptWrite(operationId, "record the refund of the physical key") {
            storageService.advanceOpenOperation(
                operationId,
                setOf(OpenOperationState.REFUNDING),
                OpenTransition(
                    OpenOperationState.FAILED,
                    if (notMoved == null) "key refunded" else "key refunded, cost not refunded: $notMoved",
                    errorMessage = if (notMoved == null) reason else "$reason; cost not refunded".take(MAX_ERROR_MESSAGE),
                    creditVirtualKeys = asVirtual,
                ),
            )
        }
        return started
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
     * Delivers the selected prize of [session] in the order of its plan in [steps]: its items on the player's thread,
     * then its currency grants once on the economy's thread without being cancellable, then its messages, its
     * broadcast and each of its reward commands on the player's thread. Before each step, [StepRecorder.begin] records
     * it as started, and the step runs only once that is stored; after it, [StepRecorder.done] records its outcome. The
     * items are added in one task that saves the player's data with `Player#saveData` once they are added, and each
     * command runs in a task of its own. Each step ends in the delivery log as:
     * - an item: confirmed as far as it fits in the inventory, with only its leftover pending; pending in full when it
     *   cannot be built; attempted, and never queued, when adding it to the inventory throws;
     * - a grant: confirmed, or failed and logged for staff to pay by hand, since a claim pays no grant; planned when
     *   the start of the grants cannot be stored, for startup recovery to pay;
     * - the messages, and the broadcast: confirmed, or failed when sending them threw;
     * - the commands: run in order up to the first that does not run, which is pending with every command after it. A
     *   command that throws stays attempted and is never run again, since it may have taken effect, and the commands
     *   after it are pending.
     *
     * When the player's thread takes no task, the opening is cancelled before a player step starts, or the start of a
     * step cannot be stored, the items, messages, broadcast or commands of that step and the commands after it are
     * pending. A step that succeeded is never queued again. Once [StepRecorder.stopped] is set, no further step runs.
     * The placeholders of the items, messages, broadcast and commands are filled in for the player as
     * [RewardPlaceholders] describes.
     */
    private suspend fun deliverPrize(session: OpeningSession, steps: StepRecorder) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        val delivery = steps.delivery
        val player = session.player
        val where = "prize '${prize.id}' of crate '${session.crate.id}' to ${player.name}"
        val winner = RewardWinner.of(player, session.crate.id)
        if (prize.items.isNotEmpty() &&
            steps.begin("the items of prize ${prize.id}", { startItems() }, { itemsNotGiven("items not recorded as started") })
        ) {
            val owed = prize.items.indices.associateWith<Int, Int?> { null }
            runCatching {
                dispatcher.runForPlayer(player) {
                    PrizeDelivery.giveItems(player, prize, owed, winner).also { saveAfterItems(player, where) }
                }
            }
                .onSuccess { outcomes -> outcomes.forEach { (index, outcome) -> settleItem(delivery, where, index, outcome) } }
                .onFailure { failure ->
                    delivery.itemsNotGiven("items not given: ${notRunReason(failure)}")
                    logNotRun(failure, "the items of $where")
                }
            steps.done("the items of prize ${prize.id}")
        }
        if (steps.stopped) return
        withContext(NonCancellable) { depositGrants(session, prize, steps) }
        if (steps.stopped) return
        if (prize.messages.isNotEmpty() &&
            steps.begin("the messages of prize ${prize.id}", { startMessages() }, { messagesNotSent("messages not recorded as started") })
        ) {
            val sent = runCatching {
                dispatcher.runForPlayer(player) { runCatching { sendMessages(session, prize, winner) }.exceptionOrNull() }
            }
            sent.onSuccess { messageFailure ->
                if (messageFailure == null) {
                    delivery.messagesSent()
                } else {
                    delivery.messagesFailed("messages not sent")
                    LogUtil.error("opening", "Could not send the messages of $where", messageFailure)
                }
                steps.done("the messages of prize ${prize.id}")
            }.onFailure { failure ->
                delivery.messagesNotSent("messages not sent: ${notRunReason(failure)}")
                delivery.broadcastNotSent("broadcast not sent: ${notRunReason(failure)}")
                delivery.commandsNotRun(from = 0)
                logNotRun(failure, "the messages, broadcast and commands of $where")
                return
            }
        }
        val broadcast = renderBroadcast(session.crate.id, prize)
        if (broadcast != null &&
            steps.begin("the broadcast of prize ${prize.id}", { startBroadcast() }, { broadcastNotSent("broadcast not recorded as started") })
        ) {
            val sent = runCatching {
                dispatcher.runForPlayer(player) {
                    runCatching { RewardPlaceholders.broadcast(player, broadcast, winner) }.exceptionOrNull()
                }
            }
            sent.onSuccess { broadcastFailure ->
                if (broadcastFailure == null) {
                    delivery.broadcastSent()
                } else {
                    delivery.broadcastFailed("broadcast not sent")
                    LogUtil.error("opening", "Could not send the broadcast of $where", broadcastFailure)
                }
                steps.done("the broadcast of prize ${prize.id}")
            }.onFailure { failure ->
                delivery.broadcastNotSent("broadcast not sent: ${notRunReason(failure)}")
                delivery.commandsNotRun(from = 0)
                logNotRun(failure, "the broadcast and commands of $where")
                return
            }
        }
        for (index in prize.commands.indices) {
            if (steps.stopped) return
            if (!currentCoroutineContext().isActive) {
                delivery.commandsNotRun(from = index)
                LogUtil.warn("Delivery cancelled for the commands of $where; queued pending")
                return
            }
            if (!steps.begin("reward command ${index + 1} of prize ${prize.id}", { startCommand(index) }, { commandsNotRun(from = index) })) {
                return
            }
            val ran = runCatching {
                dispatcher.runForPlayer(player) { PrizeDelivery.runCommands(player, prize, listOf(index), winner) }
            }
            val outcomes = ran.getOrElse { failure ->
                delivery.commandsNotRun(from = index)
                logNotRun(failure, "reward command ${index + 1} of $where")
                return
            }
            val next = settleCommand(delivery, where, prize, index, outcomes.single())
            steps.done("reward command ${index + 1} of prize ${prize.id}")
            if (!next) return
        }
    }

    /** Saves the data of [player], to whom the items of [where] were just given. Call on the player's thread. */
    private fun saveAfterItems(player: org.bukkit.entity.Player, where: String) {
        try {
            player.saveData()
        } catch (failure: Exception) {
            LogUtil.error("opening", "Could not save the data of ${player.name} after giving the items of $where", failure)
        }
    }

    /**
     * Settles the prize of [session], whose player quit or was kicked during the animation, in the delivery log of
     * [steps] without reaching the player: its items, messages, broadcast and reward commands are pending, and its
     * currency grants are paid once on the economy's thread without being cancellable, as [deliverPrize] pays them.
     */
    private suspend fun keepForPlayerWhoLeft(session: OpeningSession, steps: StepRecorder) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        val delivery = steps.delivery
        if (prize.items.isNotEmpty()) delivery.itemsNotGiven(PLAYER_LEFT_REASON)
        withContext(NonCancellable) { depositGrants(session, prize, steps) }
        delivery.messagesNotSent(PLAYER_LEFT_REASON)
        delivery.broadcastNotSent(PLAYER_LEFT_REASON)
        delivery.commandsNotRun(from = 0)
        LogUtil.warn(
            "${session.player.name} left during the opening of crate '${session.crate.id}'; the items, messages, " +
                "broadcast and commands of prize '${prize.id}' are queued pending",
        )
    }

    /**
     * Records each step of the delivery in [delivery] on the receipt [operationId] before it runs. [stopped] is set
     * once a write finds the receipt moved on by startup recovery or another server, or has an unknown outcome: the
     * opening then runs no further step and writes nothing more, and startup recovery ends the receipt.
     */
    private inner class StepRecorder(private val operationId: String, val delivery: DeliveryLog) {
        @Volatile
        var stopped = false
            private set

        /**
         * Marks a step started with [start] and stores the delivery steps. Returns true once that is stored. When it is
         * not, the step is marked with [notStarted] and false is returned, and [stopped] is set when the receipt moved
         * on or the outcome of the write is unknown. Call without being cancellable.
         */
        suspend fun begin(what: String, start: DeliveryLog.() -> Unit, notStarted: DeliveryLog.() -> Unit): Boolean {
            if (stopped) return false
            delivery.start()
            val written = store("record the start of $what")
            if (written == ReceiptWrite.Written) return true
            delivery.notStarted()
            return false
        }

        /**
         * Stores the delivery steps once [what] ended, so its outcome is recorded after its side effect. A write that is
         * not stored is logged, and the next write of the steps carries the outcome. Call without being cancellable.
         */
        suspend fun done(what: String) {
            if (!stopped) store("record the end of $what")
        }

        /** Stores the delivery steps on the receipt, setting [stopped] when the write stops the opening. */
        private suspend fun store(what: String): ReceiptWrite {
            val written = withContext(NonCancellable) {
                receiptWrite(operationId, what) {
                    storageService.advanceOpenOperation(
                        operationId,
                        SELECTED,
                        OpenTransition(OpenOperationState.PRIZE_SELECTED, update = OpenReceiptUpdate(deliverySteps = delivery.steps())),
                    )
                }
            }
            if (written.stops) stopped = true
            return written
        }
    }

    /**
     * What a pending prize of [prize] gives for the parts [owed], taken from [prize] now so that a later edit or
     * removal of the prize does not change it: each owed item as one encoded unit and the number owed, and the text of
     * each owed reward command. An item with an encoded unit in [leftovers], the part of it that did not fit the
     * inventory, keeps that unit, whose placeholders the delivery filled in, and an item in [unbuilt], which the
     * delivery could not build, keeps its definition, which the claim builds. The other owed items are built on the
     * global region thread and encoded there with their placeholders not filled in, for the claim to fill in. An item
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
                SnapshotItem.Stack(leftover, amount, filled = true)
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

    /**
     * Settles reward command [index] of [prize] from its [outcome] in [delivery]. Returns false when the command did not
     * run or threw, so no later command runs: one that did not run is pending with every command after it, and one
     * that threw stays attempted with every command after it pending.
     */
    private fun settleCommand(delivery: DeliveryLog, where: String, prize: Prize, index: Int, outcome: CommandOutcome): Boolean {
        when (outcome) {
            CommandOutcome.Ran -> delivery.commandRan(index)

            CommandOutcome.NotRun -> {
                LogUtil.error(
                    "opening",
                    "Reward command ${index + 1} of $where did not run; it and the commands after it are queued pending",
                    IllegalStateException("Command delivery failed for '${prize.commands[index]}'"),
                )
                delivery.commandsNotRun(from = index)
                return false
            }

            is CommandOutcome.Unknown -> {
                delivery.problem("command ${index + 1} outcome unknown")
                LogUtil.error(
                    "opening",
                    "Reward command ${index + 1} of $where threw, so whether it took effect is not known; it is " +
                        "not run again, and the commands after it are queued pending",
                    outcome.failure,
                )
                delivery.commandsNotRun(from = index + 1)
                return false
            }
        }
        return true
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

    /**
     * Sends the messages of [prize] to the player of [session], with the built-in placeholders of [winner]. Call on the
     * player's thread.
     */
    private fun sendMessages(session: OpeningSession, prize: Prize, winner: RewardWinner) {
        for (rendered in renderMessages(session.crate.id, prize)) {
            RewardPlaceholders.sendMessage(session.player, rendered, winner)
        }
    }

    /**
     * The messages of [prize] of the crate [crateId], with the chance variables of the crate, the prize and its tier
     * filled in.
     */
    private fun renderMessages(crateId: String, prize: Prize): List<String> {
        if (prize.messages.isEmpty()) return emptyList()
        val variables = chanceVariables(crateId, prize)
        return prize.messages.map { ProbabilityVariableService.render(it, variables) }
    }

    /**
     * The broadcast of [prize] of the crate [crateId], with the chance variables filled in as [renderMessages] fills
     * them, or null when the prize broadcasts nothing.
     */
    private fun renderBroadcast(crateId: String, prize: Prize): String? =
        prize.announcement?.let { ProbabilityVariableService.render(it, chanceVariables(crateId, prize)) }

    /** The chance variables of the crate [crateId], of [prize] and of its tier. */
    private fun chanceVariables(crateId: String, prize: Prize): Map<String, String> =
        ProbabilityVariableService.crateVariables(crateId) +
            ProbabilityVariableService.rewardVariables(crateId, prize.id) +
            (prize.tier?.let { ProbabilityVariableService.tierVariables(crateId, it) } ?: emptyMap())

    /**
     * Deposits the currency grants of [prize] through the Vault economy, in one task on the economy's thread, once
     * [steps] stored their start. Every grant is tried, and each is confirmed or failed in the delivery log. Each grant
     * not paid, because no economy is registered with Vault, the economy's thread takes no task or the deposit is not
     * paid, is logged as an error with the player and the amount, and the grants not paid are reported together. When
     * their start cannot be stored, no grant is paid and each stays planned, for startup recovery to pay.
     */
    private suspend fun depositGrants(session: OpeningSession, prize: Prize, steps: StepRecorder) {
        val grants = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>()
        if (grants.isEmpty()) return
        val delivery = steps.delivery
        val player = session.player
        val started = steps.begin("the grants of prize ${prize.id}", { startGrants() }, { grantsNotStarted() })
        if (!started) {
            if (!steps.stopped) {
                LogUtil.warn(
                    "The start of the currency grants of prize ${prize.id} of crate ${session.crate.id} for " +
                        "${player.name} could not be stored, so they were not paid; the next startup pays them",
                )
            }
            return
        }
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
        steps.done("the grants of prize ${prize.id}")
        if (unpaid.isEmpty()) return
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

    /**
     * Writes the receipt of [operation], refused before its key was consumed, as failed with [message]. Writes nothing
     * when the receipt was already sent to storage, which then holds its state.
     */
    private suspend fun refuse(operation: ReceiptDraft, message: String) {
        if (operation.inserted) return
        storageService.recordOpenOperation(
            operation.create(OpenOperationState.FAILED, message, keysDebited = 0, errorMessage = message),
            debitVirtualKeys = false,
        )
    }

    /**
     * The receipt of one opening before it is written: the UUID [operationId] it is stored under, the request id
     * [requestId], the server [serverId] that runs it, the limits the opening counted against, which [reserve] sets,
     * and the total [charged] through the economy once its withdraw is recorded.
     */
    private class ReceiptDraft(
        val operationId: String,
        val requestId: String,
        val player: org.bukkit.entity.Player,
        val crate: CrateDefinition,
        val keyType: KeyType,
        val serverId: String?,
    ) {
        var limitReservations: List<LimitReservation> = emptyList()

        /** True once the insert of this receipt was sent to storage; the receipt is then only advanced, never inserted. */
        @Volatile
        var inserted: Boolean = false

        @Volatile
        var charged: BigDecimal = BigDecimal.ZERO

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
            serverId = serverId,
        )
    }

    /**
     * The delivery plan of [prize] and how far each step got. The plan runs its items, then each currency grant, then
     * its messages, then its broadcast, then each reward command, and [steps] lists them in that order, each starting
     * [DeliveryStepStatus.PLANNED] and [DeliveryStepStatus.ATTEMPTED] once it starts. An item given in part is listed
     * as a confirmed step for what was given and a pending step for its leftover, and each item step names the item by
     * its number in the prize, as `item 2: DIAMOND x37`. May be changed and read from any thread.
     */
    private class DeliveryLog(private val prize: Prize) {
        private val itemNames = prize.items.mapIndexed { index, item -> "item ${index + 1}: ${PrizeDelivery.describe(item)}" }
        private val items = MutableList(prize.items.size) { ItemStep(DeliveryStepStatus.PLANNED) }
        private val grantAmounts = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>().map { it.amount.toPlainString() }
        private val grants = MutableList(grantAmounts.size) { DeliveryStepStatus.PLANNED }
        private var messages = if (prize.messages.isEmpty()) null else DeliveryStepStatus.PLANNED
        private var broadcast = if (prize.announcement == null) null else DeliveryStepStatus.PLANNED
        private val commands = MutableList(prize.commands.size) { DeliveryStepStatus.PLANNED }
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
            broadcast?.let { add(DeliveryStep(DeliveryStep.BROADCAST, it, "broadcast")) }
            commands.forEachIndexed { index, status -> add(DeliveryStep(DeliveryStep.COMMAND, status, prize.commands[index])) }
        }

        /** Whether every step is confirmed. */
        @Synchronized
        fun allConfirmed(): Boolean =
            items.all { it.status == DeliveryStepStatus.CONFIRMED } &&
                grants.all { it == DeliveryStepStatus.CONFIRMED } &&
                (messages ?: DeliveryStepStatus.CONFIRMED) == DeliveryStepStatus.CONFIRMED &&
                (broadcast ?: DeliveryStepStatus.CONFIRMED) == DeliveryStepStatus.CONFIRMED &&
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

        /** Every item started. */
        @Synchronized
        fun startItems() {
            items.indices.forEach { items[it] = ItemStep(DeliveryStepStatus.ATTEMPTED) }
        }

        /** Every currency grant started. */
        @Synchronized
        fun startGrants() {
            grants.indices.forEach { grants[it] = DeliveryStepStatus.ATTEMPTED }
        }

        /** No currency grant started, since their start could not be stored, so each stays planned. */
        @Synchronized
        fun grantsNotStarted() {
            grants.indices.forEach { grants[it] = DeliveryStepStatus.PLANNED }
            problems += "currency grants left to startup recovery"
        }

        /** Whether a currency grant is still planned. */
        @Synchronized
        fun grantsPlanned(): Boolean = grants.any { it == DeliveryStepStatus.PLANNED }

        /** The messages started. */
        @Synchronized
        fun startMessages() {
            if (messages != null) messages = DeliveryStepStatus.ATTEMPTED
        }

        /** Reward command [index] started. */
        @Synchronized
        fun startCommand(index: Int) {
            commands[index] = DeliveryStepStatus.ATTEMPTED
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

        /** The broadcast started. */
        @Synchronized
        fun startBroadcast() {
            if (broadcast != null) broadcast = DeliveryStepStatus.ATTEMPTED
        }

        /** The broadcast was sent. */
        @Synchronized
        fun broadcastSent() {
            if (broadcast != null) broadcast = DeliveryStepStatus.CONFIRMED
        }

        /** The broadcast did not start, for [reason], so it is pending. */
        @Synchronized
        fun broadcastNotSent(reason: String) {
            if (broadcast == null) return
            broadcast = DeliveryStepStatus.PENDING
            problems += reason
        }

        /** Sending the broadcast threw, for [reason], so it is failed and never sent again. */
        @Synchronized
        fun broadcastFailed(reason: String) {
            if (broadcast == null) return
            broadcast = DeliveryStepStatus.FAILED
            problems += reason
        }

        /** Whether the broadcast is pending. */
        @Synchronized
        fun broadcastPending(): Boolean = broadcast == DeliveryStepStatus.PENDING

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

        /** The prize id of an empty roll on its receipt and in the open log. */
        const val EMPTY_PRIZE = "__empty__"

        /** The prize name of an empty roll in the open log. */
        const val EMPTY_PRIZE_NAME = "Empty Roll"

        /** The receipt step of a physical key whose removal starts. */
        const val PHYSICAL_REMOVAL_STARTED = "physical key removal started"

        /** The state a receipt is in while its prize is delivered. */
        val SELECTED = setOf(OpenOperationState.PRIZE_SELECTED)

        /** Why the player steps of a prize did not run when the player quit or was kicked during the animation. */
        const val PLAYER_LEFT_REASON = "player left during the opening"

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
     * grant was not paid, the messages or the broadcast were not sent, or adding an item or running a command failed
     * in a way that leaves its outcome unknown. Each is logged for staff.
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
