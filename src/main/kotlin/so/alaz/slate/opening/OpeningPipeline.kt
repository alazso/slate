package so.alaz.slate.opening

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.bukkit.Bukkit
import org.bukkit.event.Event
import so.alaz.slate.crate.CrateCost
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateOpenEligibility
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.economy.CurrencyAccount
import so.alaz.slate.economy.CurrencyAmount
import so.alaz.slate.economy.EconomyBalanceResult
import so.alaz.slate.economy.EconomyContext
import so.alaz.slate.economy.EconomyMutationResult
import so.alaz.slate.economy.SlateEconomyService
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
import so.alaz.slate.storage.OpenOperationCreate
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.InventoryFit
import so.alaz.taffy.platform.TaskGate
import java.util.UUID

class OpeningPipeline(
    private val keyService: KeyService,
    private val prizeEngine: PrizeEngine,
    private val pityTracker: PityTracker,
    private val storageService: StorageService,
    private val dispatcher: Dispatcher,
    private val crateEligibilityService: CrateEligibilityService,
    private val economyService: SlateEconomyService? = null,
) {
    private val openings = TaskGate()

    /**
     * Whether [player] could open [crate] [amount] times now. [eligibility] is the result of
     * [CrateEligibilityService.canOpen] when the caller read it on the player's thread; when it is null, it is read
     * there through [runForPlayer]. Throws [EntityUnavailableException] when the player's thread takes no task.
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

        val account = CurrencyAccount.player(player.uniqueId)
        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        if (currencyCosts.isNotEmpty() && economyService == null) {
            return OpenPreflightResult.Blocked(FailureReason.INSUFFICIENT_CURRENCY)
        }
        val balances = mutableMapOf<Pair<String, String>, CurrencyAmount>()
        for (cost in currencyCosts) {
            val key = (cost.provider ?: "default") to cost.currency
            val balance = balances.getOrPut(key) {
                when (val result = economyService!!.getBalance(account, cost.provider, cost.currency)) {
                    is EconomyBalanceResult.Success -> result.balance
                    else -> return OpenPreflightResult.Blocked(FailureReason.INSUFFICIENT_CURRENCY)
                }
            }
            val totalCost = cost.amount.multipliedBy(requestedAmount)
            if (balance < totalCost) {
                return OpenPreflightResult.Blocked(FailureReason.INSUFFICIENT_CURRENCY)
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
        var bound = maxByKeys.coerceAtMost(cap)
        if (bound <= 0) return 0

        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        if (currencyCosts.isEmpty() || economyService == null) return bound

        val account = CurrencyAccount.player(player.uniqueId)
        val balances = mutableMapOf<Pair<String, String>, CurrencyAmount>()
        for (cost in currencyCosts) {
            val key = (cost.provider ?: "default") to cost.currency
            val balance = balances.getOrPut(key) {
                when (val result = economyService.getBalance(account, cost.provider, cost.currency)) {
                    is EconomyBalanceResult.Success -> result.balance
                    else -> return 0
                }
            }
            if (cost.amount.minorUnits.signum() <= 0) continue
            val maxByCost = balance.minorUnits.divide(cost.amount.minorUnits).toLong()
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
            bound = bound.coerceAtMost(maxByCost)
            if (bound <= 0) return 0
        }
        return bound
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
     * disabling, the opening is recorded as failed, its currency charges are refunded, no key is consumed, and
     * [EntityUnavailableException] is thrown. Once the key is consumed the opening runs to its end, and a prize the
     * player's thread does not take is kept pending.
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
     * opening waiting on a player's thread has resumed, and before storage closes, so the openings record their
     * prizes.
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
        val operation = storageService.createOrGetOpenOperation(
            OpenOperationCreate(
                operationId = requestId?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
                requestId = requestId,
                uuid = player.uniqueId,
                crateId = crate.id,
                keyType = keyType,
            ),
        )
        when (operation.state) {
            OpenOperationState.DELIVERED -> return OpeningResult.Success(operation.prizeId ?: "__delivered__")
            OpenOperationState.RECOVERABLE -> return OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
            OpenOperationState.FAILED -> return OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT)
            else -> Unit
        }

        val session = OpeningSession(player, crate, keyType)
        val account = CurrencyAccount.player(player.uniqueId)
        val successfulCharges = mutableListOf<AppliedCurrencyCharge>()
        val gate = try {
            chargeAndConsume(operation.operationId, player, crate, keyType, checkCooldown, account, successfulCharges)
        } catch (unavailable: EntityUnavailableException) {
            withContext(NonCancellable) {
                refundCharges(operation.operationId, account, crate.id, keyType, successfulCharges)
                failOperation(operation.operationId, "player unavailable")
            }
            throw unavailable
        }
        val skipAnimation = when (gate) {
            is KeyGate.Refused -> return gate.failure
            is KeyGate.Consumed -> gate.skipAnimation
        }
        session.keyConsumed = true
        storageService.updateOpenOperation(operation.operationId, OpenOperationState.KEY_CONSUMED)
        storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.KEY_CONSUMED, "key consumed")
        fireForPlayer(player, KeyConsumeEvent(player, crate, keyType))

        val pityCount = pityTracker.increment(player.uniqueId, crate.id)
        val prize = prizeEngine.selectPrize(
            crate = crate,
            pityTier = crate.pityConfig?.guaranteedTier?.takeIf { crate.pityConfig.enabled && pityCount >= crate.pityConfig.opensRequired },
            pityCount = pityCount,
        )
        session.selectedPrize = prize
        storageService.updateOpenOperation(
            operation.operationId,
            OpenOperationState.PRIZE_SELECTED,
            prizeId = prize?.id,
        )
        storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.PRIZE_SELECTED, "prize selected")

        if (prize != null && crate.pityConfig?.enabled == true && prize.tier == crate.pityConfig.guaranteedTier) {
            pityTracker.reset(player.uniqueId, crate.id)
        }

        if (prize == null) {
            storageService.logOpen(player.uniqueId, crate.id, "__empty__", "Empty Roll", keyType)
            if (writeCooldown) {
                setCooldownNow(player.uniqueId, crate)
            }
            storageService.updateOpenOperation(operation.operationId, OpenOperationState.DELIVERED, prizeId = "__empty__")
            storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.DELIVERED, "empty roll delivered")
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

        val deliveryFailure = runCatching { deliverPrize(session, operation.operationId) }.exceptionOrNull()
        if (deliveryFailure != null) {
            // The key is consumed, so the pending prize is recorded also when the opening was cancelled.
            withContext(NonCancellable) {
                storageService.addPendingPrize(player.uniqueId, crate.id, prize.id)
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
                storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.RECOVERABLE, "delivery failed, queued pending")
            }
            return OpeningResult.Failure(FailureReason.DELIVERY_FAILED)
        }

        // The prize was given, so the opening is recorded as delivered also when it was cancelled meanwhile.
        withContext(NonCancellable) {
            storageService.logOpen(player.uniqueId, crate.id, prize.id, prize.name, keyType)
            if (writeCooldown) {
                setCooldownNow(player.uniqueId, crate)
            }
            storageService.updateOpenOperation(operation.operationId, OpenOperationState.DELIVERED, prizeId = prize.id)
            storageService.appendOpenOperationStep(operation.operationId, OpenOperationState.DELIVERED, "prize delivered")
        }
        fireForPlayer(player, CrateOpenPostEvent(player, crate))
        fireForPlayer(player, CratePrizeWinEvent(player, crate, prize))
        return OpeningResult.Success(prize.id)
    }

    /**
     * Checks that [player] may open [crate] now, charges its currency costs and consumes its key. Returns
     * [KeyGate.Refused], with the operation recorded as failed and the charges refunded, when a check fails, a
     * pre-open event listener cancels or the key cannot be consumed. The eligibility checks and whether the animation
     * is skipped are read in one task on the player's thread. Each charge made is added to [charges]. Throws
     * [EntityUnavailableException] when the player's thread takes no task, with no key consumed.
     */
    private suspend fun chargeAndConsume(
        operationId: String,
        player: org.bukkit.entity.Player,
        crate: CrateDefinition,
        keyType: KeyType,
        checkCooldown: Boolean,
        account: CurrencyAccount,
        charges: MutableList<AppliedCurrencyCharge>,
    ): KeyGate {
        val (eligibility, skipAnimation) = dispatcher.runForPlayer(player) {
            crateEligibilityService.canOpen(player, crate) to skipsAnimation(player, crate)
        }
        if (!eligibility.allowed) {
            failOperation(operationId, "eligibility failed: ${eligibility.failureReason}")
            return KeyGate.Refused(OpeningResult.Failure(eligibility.failureReason ?: FailureReason.CANCELLED_BY_EVENT))
        }

        if (checkCooldown && isCooldownActive(player.uniqueId, crate)) {
            failOperation(operationId, "cooldown active")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.ON_COOLDOWN))
        }

        if (crate.maxPulls != -1 && storageService.countOpens(player.uniqueId, crate.id) >= crate.maxPulls) {
            failOperation(operationId, "max pulls reached")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.MAX_PULLS_REACHED))
        }

        val availableKeys = keyService.countKeys(player, crate, keyType)
        if (availableKeys < crate.requiredKeys) {
            val reason = if (availableKeys <= 0) FailureReason.NO_KEY else FailureReason.INSUFFICIENT_KEYS
            failOperation(operationId, "insufficient keys: required=${crate.requiredKeys}, available=$availableKeys")
            return KeyGate.Refused(
                OpeningResult.Failure(
                    reason = reason,
                    requiredKeys = crate.requiredKeys,
                    availableKeys = availableKeys,
                ),
            )
        }

        val currencyCosts = crate.costs.filterIsInstance<CrateCost.CurrencyCost>()
        if (currencyCosts.isNotEmpty() && economyService == null) {
            failOperation(operationId, "currency service unavailable")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
        }
        for ((index, cost) in currencyCosts.withIndex()) {
            val balanceResult = economyService!!.getBalance(account, cost.provider, cost.currency)
            when (balanceResult) {
                is EconomyBalanceResult.Success -> {
                    if (balanceResult.balance < cost.amount) {
                        failOperation(operationId, "insufficient currency: provider=${cost.provider} currency=${cost.currency}")
                        storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, "currency_check failed index=$index")
                        return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
                    }
                }

                else -> {
                    failOperation(operationId, "currency provider unavailable: provider=${cost.provider} currency=${cost.currency}")
                    storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, "currency_check failed index=$index")
                    return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
                }
            }
        }
        if (currencyCosts.isNotEmpty()) {
            storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_check success count=${currencyCosts.size}")
        }

        val preEvent = CrateOpenPreEvent(player, crate, keyType)
        dispatcher.runForPlayer(player) { Bukkit.getPluginManager().callEvent(preEvent) }
        // An opening cancelled while the event ran ends here, before it charges currency or consumes a key.
        currentCoroutineContext().ensureActive()
        if (preEvent.isCancelled) {
            failOperation(operationId, "cancelled by event")
            return KeyGate.Refused(OpeningResult.Failure(FailureReason.CANCELLED_BY_EVENT))
        }

        for ((index, cost) in currencyCosts.withIndex()) {
            val withdrawResult = economyService!!.withdraw(
                account = account,
                providerId = cost.provider,
                currencyId = cost.currency,
                amount = cost.amount,
                context = EconomyContext(
                    operationId = operationId,
                    transactionKey = "cost:$index",
                    reason = "crate_open_cost:${crate.id}",
                    metadata = mapOf("crateId" to crate.id, "keyType" to keyType.serialized()),
                ),
            )
            when (withdrawResult) {
                is EconomyMutationResult.Success -> {
                    charges += AppliedCurrencyCharge(index, cost)
                    storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_withdraw success index=$index")
                }

                is EconomyMutationResult.InsufficientFunds -> {
                    refundCharges(operationId, account, crate.id, keyType, charges)
                    failOperation(operationId, "currency withdraw failed: insufficient funds")
                    return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
                }

                else -> {
                    refundCharges(operationId, account, crate.id, keyType, charges)
                    failOperation(operationId, "currency withdraw failed: ${withdrawResult.javaClass.simpleName}")
                    return KeyGate.Refused(OpeningResult.Failure(FailureReason.INSUFFICIENT_CURRENCY))
                }
            }
        }

        if (!keyService.consumeKey(player, crate, keyType)) {
            refundCharges(operationId, account, crate.id, keyType, charges)
            charges.clear()
            failOperation(operationId, "key consume failed")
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
        return KeyGate.Consumed(skipAnimation)
    }

    /**
     * Whether [player] skips the animation of [crate]: only when its skip permission is set for the player and
     * granted, so an operator or a default grant does not skip it. Call on the thread that owns [player].
     */
    private fun skipsAnimation(player: org.bukkit.entity.Player, crate: CrateDefinition): Boolean {
        val permission = crate.animation?.skipPermission?.takeIf { it.isNotBlank() } ?: return false
        return player.isPermissionSet(permission) && player.hasPermission(permission)
    }

    /** What [chargeAndConsume] did: refused the opening with [Refused.failure], or consumed its key. */
    private sealed interface KeyGate {
        data class Refused(val failure: OpeningResult.Failure) : KeyGate

        data class Consumed(val skipAnimation: Boolean) : KeyGate
    }

    /**
     * Gives the items, runs the commands and sends the messages of the selected prize on the player's thread, a step
     * skipped for a prize that has none of them, then deposits its currency grants once, without being cancellable.
     * Each deposit carries [operationId] and the transaction key `reward:<index>` of its grant. The player's step gives
     * no item and runs no command unless every item stack of the prize fits in the player's inventory.
     *
     * The grants are deposited also when the player's step fails, whatever the reason: the player's thread took no
     * task ([EntityUnavailableException]), the opening was cancelled before the step ran ([CancellationException]), the
     * item stacks do not all fit ([InventoryFullException]), a reward command failed or a prize item is invalid. The
     * prize is then kept pending, and claiming it gives its items and runs its commands only, so its grants are paid
     * here or not at all. The player's step failure is rethrown after the deposits. When a deposit fails, its failure is
     * thrown instead, with the player's step failure added to it as suppressed.
     */
    private suspend fun deliverPrize(session: OpeningSession, operationId: String) {
        val prize = requireNotNull(session.selectedPrize) { "Prize must be selected before delivery" }
        val playerStepFailure = if (prize.items.isEmpty() && prize.commands.isEmpty() && prize.messages.isEmpty()) {
            null
        } else {
            runCatching { deliverOnPlayerThread(session, prize) }.exceptionOrNull()
        }
        try {
            withContext(NonCancellable) { depositGrants(session, prize, operationId) }
        } catch (grantFailure: Throwable) {
            playerStepFailure?.let(grantFailure::addSuppressed)
            throw grantFailure
        }
        if (playerStepFailure != null) {
            throw playerStepFailure
        }
    }

    private suspend fun deliverOnPlayerThread(session: OpeningSession, prize: Prize) {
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
            for (cmd in prize.commands) {
                val prepared = cmd.replace("%player%", session.player.name)
                val ok = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), prepared)
                if (!ok) {
                    throw IllegalStateException("Command delivery failed for '$cmd'")
                }
            }
            for (message in prize.messages) {
                val variables = ProbabilityVariableService.crateVariables(session.crate.id) +
                    ProbabilityVariableService.rewardVariables(session.crate.id, prize.id) +
                    (prize.tier?.let { ProbabilityVariableService.tierVariables(session.crate.id, it) } ?: emptyMap())
                val rendered = ProbabilityVariableService.render(message, variables)
                so.alaz.slate.api.SlateAPI.messages()?.sendTemplate(session.player, rendered)
            }
        }
    }

    private suspend fun depositGrants(session: OpeningSession, prize: Prize, operationId: String) {
        val account = CurrencyAccount.player(session.player.uniqueId)
        val grants = prize.grants.filterIsInstance<PrizeGrant.CurrencyGrant>()
        if (grants.isNotEmpty() && economyService == null) {
            error("Currency service unavailable for reward grants")
        }
        for ((index, grant) in grants.withIndex()) {
            val result = economyService!!.deposit(
                account = account,
                providerId = grant.provider,
                currencyId = grant.currency,
                amount = grant.amount,
                context = EconomyContext(
                    operationId = operationId,
                    transactionKey = "reward:$index",
                    reason = "crate_reward_grant:${session.crate.id}:${prize.id}",
                    metadata = mapOf("crateId" to session.crate.id, "prizeId" to prize.id),
                ),
            )
            when (result) {
                is EconomyMutationResult.Success -> Unit

                else -> error("Currency reward grant failed for provider='${grant.provider}', currency='${grant.currency}'")
            }
        }
        if (grants.isNotEmpty()) {
            storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_reward_deposit success count=${grants.size}")
        }
    }

    /** Calls [event] on the player's thread. Returns false, without calling it, when that thread takes no task. */
    private suspend fun fireForPlayer(player: org.bukkit.entity.Player, event: Event): Boolean =
        try {
            dispatcher.runForPlayer(player) { Bukkit.getPluginManager().callEvent(event) }
            true
        } catch (_: EntityUnavailableException) {
            false
        }

    private suspend fun failOperation(operationId: String, message: String) {
        storageService.updateOpenOperation(
            operationId = operationId,
            state = OpenOperationState.FAILED,
            errorMessage = message,
        )
        storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, message)
    }

    private suspend fun refundCharges(
        operationId: String,
        account: CurrencyAccount,
        crateId: String,
        keyType: KeyType,
        charges: List<AppliedCurrencyCharge>,
    ) {
        for (charge in charges) {
            val result = economyService?.deposit(
                account = account,
                providerId = charge.cost.provider,
                currencyId = charge.cost.currency,
                amount = charge.cost.amount,
                context = EconomyContext(
                    operationId = operationId,
                    transactionKey = "cost-refund:${charge.index}",
                    reason = "crate_open_refund:$crateId",
                    metadata = mapOf("crateId" to crateId, "keyType" to keyType.serialized()),
                ),
            )
            if (result is EconomyMutationResult.Success) {
                storageService.appendOpenOperationStep(operationId, OpenOperationState.CREATED, "currency_refund success index=${charge.index}")
            } else {
                storageService.appendOpenOperationStep(operationId, OpenOperationState.FAILED, "currency_refund failed index=${charge.index}")
            }
        }
    }

    private data class AppliedCurrencyCharge(
        val index: Int,
        val cost: CrateCost.CurrencyCost,
    )

    private fun KeyType.serialized(): String = when (this) {
        KeyType.Physical -> "PHYSICAL"
        KeyType.Virtual -> "VIRTUAL"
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
}
