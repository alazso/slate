package so.alaz.slate.key

import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.storage.QueuedDelivery
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.TaskGate

/**
 * A physical key give that gave and queued no key, such as one whose give could not be queued or whose store
 * delivery could not be recorded.
 */
class KeysNotGivenException(message: String) : IllegalStateException(message)

/** What [KeyGives.givePhysical] did. */
sealed interface PhysicalGive {
    /** The keys arrived as [delivery] says, with [PhysicalKeyDelivery.virtual] credited as virtual keys. */
    data class Delivered(val delivery: PhysicalKeyDelivery) : PhysicalGive

    /**
     * The give is queued and delivered once the player is online, and, when [waitingFor] is not null, once that item
     * plugin has loaded its items.
     */
    data class Queued(val waitingFor: CustomItemPlugin?) : PhysicalGive

    /** The store transaction of the give already gave keys of the crate to the player, so nothing was given. */
    data object Repeated : PhysicalGive
}

/**
 * Gives keys to players and tells each player what arrived, unless the give is silent: [notify] sends the message
 * under a key of [MessageKeys] to a player and may be called on any thread.
 *
 * A physical give to an online player puts the keys in the inventory, and the keys that do not fit are dropped at the
 * player's feet or credited as virtual keys, as [inventoryFull] says. A physical give to an offline player, to one
 * whose thread takes no task, or whose key item plugin is still loading its items, is stored as a [QueuedKeyGive]. A
 * give whose key item cannot be built for another reason, which loading does not end, gives and queues nothing. A
 * delivery of the queued gives of a player runs when the player joins, when the give is queued while the player is
 * online, and for every online player through [deliverOnline], which Slate runs once an item plugin has loaded its
 * items. A give queued for an item plugin that has loaded its items meanwhile is delivered at once. A delivery takes
 * the player's rows under a claim id of [identity] through [StorageService.takeQueuedKeyGives], so a row is delivered
 * by one delivery, also on another server sharing the database. It gives each row on the player's thread, then
 * removes the row and credits the keys that did not fit as virtual keys in one transaction through
 * [StorageService.settleQueuedKeyGive], whether the keys went into the inventory, to the ground or to virtual keys. A
 * row whose give gave nothing, because the player's thread took no task, the crate is not loaded or its key cannot be
 * built yet, is given back to the queue; when the thread took no task because the player left and is online again,
 * the rows are delivered to the player now online. A row whose give failed in another way, or whose removal failed,
 * stays held, is never given again on its own, and is listed by `/slate audit` once it has been held for long, since
 * its keys may have arrived.
 *
 * A physical give with a store transaction to an online player first builds a key item on the player's thread
 * through [buildKey]. It then records the delivery and stores the give as a queued row in one transaction through
 * [StorageService.queueKeyDeliveries]: a row held by the give itself when the key was built, and a row held by no
 * delivery when the player's thread took no task or the item plugin is still loading, so a stop at any point leaves
 * either no record, which the store's retry gives, or a row that is delivered or listed as held. The held row is then
 * given as a queued row is.
 *
 * Each give that gives or queues keys writes a [KeyGiveRecord] of what ran it and where the keys went, which
 * `/slate audit` lists: a virtual give and a queued give in the transaction that credits or queues the keys, a
 * delivered queued give and a delivered physical give with a store transaction in the transaction that removes its
 * row, and any other physical give to an online player in the transaction that credits the keys that did not fit as
 * virtual keys, after the keys are given.
 *
 * Thread-safe.
 */
internal class KeyGives(
    private val scope: CoroutineScope,
    private val keyService: KeyService,
    private val storage: StorageService,
    private val identity: ServerIdentity,
    private val crates: (String) -> CrateDefinition?,
    private val onlinePlayer: (UUID) -> Player?,
    private val onlinePlayers: () -> Collection<Player>,
    private val inventoryFull: () -> InventoryFull,
    private val loading: (CustomItemPlugin) -> Boolean,
    private val buildKey: suspend (Player?, CrateDefinition) -> Unit,
    private val notify: (Player, String, Map<String, Any?>) -> Unit,
) : Listener {
    private val deliveries = TaskGate()

    /** The server id each [KeyGiveRecord] of this server records. */
    val serverId: String
        get() = identity.serverId

    /**
     * Gives [amount] virtual keys of [crate] to the player [playerId], named [playerName], recorded as a give by
     * [source], and tells the player unless [silent]. With [delivery], the give is recorded through
     * [StorageService.recordKeyDelivery] in the transaction that credits the keys, and gives nothing when the delivery
     * is already recorded. Returns whether the keys were given.
     */
    suspend fun giveVirtual(
        playerId: UUID,
        playerName: String?,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): Boolean {
        val record = record(playerId, playerName, crate.id, KeyType.Virtual, amount, source, delivery?.transactionId)
            .copy(virtual = amount)
        if (delivery == null) {
            storage.recordKeyGive(record)
        } else if (!storage.recordKeyDelivery(delivery, creditVirtualKeys = true, give = record)) {
            return false
        }
        notifyVirtual(playerId, crate, amount, silent)
        return true
    }

    /**
     * Gives [amount] physical keys of [crate] to the online [player], recorded as a give by [source], and tells the
     * player what arrived unless [silent]. When the player's thread takes no task or the key item plugin is still
     * loading its items, the give is queued instead. With [delivery], the give runs as [giveDeliveries] runs it.
     *
     * @throws CrateConfigException having given and recorded nothing, when the key cannot be built for another reason
     */
    suspend fun givePhysical(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): PhysicalGive {
        if (delivery == null) return giveOrQueue(player, crate, amount, silent, source)
        return giveDeliveries(listOf(player to delivery), crate, amount, silent, source).getValue(player.uniqueId).getOrThrow()
    }

    /**
     * Gives [amount] physical keys of [crate] to each online player of [gives] under its store delivery, recorded as a
     * give by [source], telling each what arrived unless [silent], and returns what each give did by player. Each
     * player of [gives] is a different player.
     *
     * A key item is first built on each player's thread through [buildKey]. A player whose key cannot be built, for a
     * reason other than the item plugin still loading, gets [CrateConfigException], with nothing recorded. The
     * deliveries of the other players are then recorded in one transaction through
     * [StorageService.queueKeyDeliveries], each with its give stored as a queued row: held by this give for a player
     * whose key was built, and held by no delivery, with its [KeyGiveRecord], for a player whose thread took no task
     * or whose item plugin is still loading, who gets [PhysicalGive.Queued]. A player whose delivery is already
     * recorded gets [PhysicalGive.Repeated]. When that transaction fails, every player of it gets
     * [KeysNotGivenException], with nothing recorded.
     *
     * Each held row is then given on its player's thread, at the same time for every player, and settled as a queued
     * delivery settles it, with the player's [KeyGiveRecord]. A give that gave nothing because the player's thread
     * took no task or the item plugin started loading gives the row back to the queue with a [KeyGiveRecord] of the
     * keys queued, and gets [PhysicalGive.Queued]. A give whose key cannot be built removes the row and the record of
     * its delivery in one transaction, and gets [CrateConfigException]. A give that failed in another way, or whose row
     * could not be settled, given back or removed, leaves the row held, which `/slate audit` lists.
     */
    suspend fun giveDeliveries(
        gives: List<Pair<Player, KeyDelivery>>,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
    ): Map<UUID, Result<PhysicalGive>> {
        val results = LinkedHashMap<UUID, Result<PhysicalGive>>()
        val built = coroutineScope {
            gives.map { (player, delivery) -> async { Triple(player, delivery, tryBuildKey(player, crate)) } }.awaitAll()
        }
        val queued = built.mapNotNull { (player, delivery, build) ->
            val give = QueuedKeyGive(player.uniqueId, player.name, crate.id, amount, silent, delivery.transactionId)
            when (build) {
                is KeyBuild.Refused -> {
                    results[player.uniqueId] = Result.failure(build.failure)
                    null
                }

                KeyBuild.Built -> QueuedDelivery(delivery, give, held = true)

                is KeyBuild.Waiting -> {
                    val record = record(player.uniqueId, player.name, crate.id, KeyType.Physical, amount, source, delivery.transactionId)
                    QueuedDelivery(delivery, give, held = false, record = record.copy(queued = amount))
                }
            }
        }
        val claimId = identity.newClaimId()
        if (queued.isEmpty()) return results
        val stored = try {
            storage.queueKeyDeliveries(queued, claimId, identity.serverId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error(
                "storage",
                "Recording the give of $amount physical key(s) of crate '${crate.id}' to ${queued.size} player(s) with " +
                    "a store transaction failed, so none was given: ${queued.joinToString(", ") { it.give.playerName }}",
                failure,
            )
            val notGiven = failure.message ?: failure.javaClass.simpleName
            queued.forEach {
                results[it.delivery.uuid] = Result.failure(KeysNotGivenException(notGiven).apply { initCause(failure) })
            }
            return results
        }.associateBy { it.uuid }
        val held = mutableListOf<Triple<Player, KeyDelivery, QueuedKeyGive>>()
        built.forEach { (player, delivery, build) ->
            if (build is KeyBuild.Refused) return@forEach
            val row = stored[player.uniqueId]
            when {
                row == null -> results[player.uniqueId] = Result.success(PhysicalGive.Repeated)
                build is KeyBuild.Waiting -> {
                    logQueued(row, build.plugin)
                    deliverAfterQueue(row.uuid, build.plugin, unavailable = player.takeIf { build.plugin == null })
                    results[player.uniqueId] = Result.success(PhysicalGive.Queued(build.plugin))
                }

                else -> held += Triple(player, delivery, row)
            }
        }
        val given = coroutineScope {
            held.map { (player, delivery, row) ->
                async {
                    val result = try {
                        Result.success(giveHeld(player, crate, row, claimId, source, delivery))
                    } catch (failure: Exception) {
                        if (failure is CancellationException) throw failure
                        Result.failure(failure)
                    }
                    player.uniqueId to result
                }
            }.awaitAll()
        }
        given.forEach { (playerId, result) -> results[playerId] = result }
        return results
    }

    /**
     * Queues a give of [amount] physical keys of [crate] to the player [playerId], named [playerName], delivered when
     * the player is online, and recorded as a give by [source]. With [delivery], the give is recorded in the same
     * transaction and queued only when the delivery is not recorded yet. Returns whether the give was queued. When the
     * player is online, the queued gives are delivered at once.
     *
     * A key item of [crate] is first built on the global region thread through [buildKey]. A give whose item plugin is
     * still loading its items is queued.
     *
     * @throws CrateConfigException having queued nothing, when the key item cannot be built for another reason
     */
    suspend fun queue(
        playerId: UUID,
        playerName: String,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
        delivery: KeyDelivery? = null,
    ): Boolean {
        val waitingFor = try {
            buildKey(null, crate)
            null
        } catch (loading: ItemPluginLoadingException) {
            loading.plugin
        }
        val give = QueuedKeyGive(playerId, playerName, crate.id, amount, silent, delivery?.transactionId)
        val record = record(playerId, playerName, crate.id, KeyType.Physical, amount, source, delivery?.transactionId)
            .copy(queued = amount)
        if (!storage.queueKeyGive(give, delivery, record)) return false
        logQueued(give, waitingFor)
        deliverAfterQueue(playerId, waitingFor, unavailable = null)
        return true
    }

    /** Tells the online player [playerId] that [amount] virtual keys of [crate] arrived, unless [silent]. */
    fun notifyVirtual(playerId: UUID, crate: CrateDefinition, amount: Int, silent: Boolean) {
        if (silent || amount <= 0) return
        val player = onlinePlayer(playerId) ?: return
        notify(player, MessageKeys.KEYS_VIRTUAL_RECEIVED, values(crate, amount))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        deliverQueued(event.player)
    }

    /** Delivers the queued gives of every online player, each in a coroutine of the scope. */
    fun deliverOnline() {
        onlinePlayers().forEach(::deliverQueued)
    }

    /** Delivers the queued gives of [player] in a coroutine of the scope. Does nothing once [close] has begun. */
    fun deliverQueued(player: Player) {
        if (!deliveries.enter()) return
        val exited = AtomicBoolean()
        val exit = { if (exited.compareAndSet(false, true)) deliveries.exit() }
        // The completion handler exits for a coroutine cancelled before its body started.
        scope.launch {
            try {
                deliver(player)
            } finally {
                exit()
            }
        }.invokeOnCompletion { exit() }
    }

    /**
     * Runs [give], a batch of a [KeyGiveAll], so that [close] waits for it, and returns true. Returns false without
     * running it once [close] has begun.
     */
    suspend fun whileOpen(give: suspend () -> Unit): Boolean {
        if (!deliveries.enter()) return false
        try {
            give()
        } finally {
            deliveries.exit()
        }
        return true
    }

    /**
     * Refuses every later delivery and give-all batch, then waits up to [wait] for the running ones to end. Returns
     * how many are still running: 0 once all have ended. Slate calls this while it disables, after the scheduler has
     * closed and before storage closes, so a running delivery gives its rows back or removes them, and a running
     * give-all batch records its keys.
     */
    fun close(wait: Duration): Int = deliveries.close(wait)

    /** Gives as [givePhysical] does without a store transaction. */
    private suspend fun giveOrQueue(
        player: Player,
        crate: CrateDefinition,
        amount: Int,
        silent: Boolean,
        source: KeyGiveSource,
    ): PhysicalGive {
        val record = record(player.uniqueId, player.name, crate.id, KeyType.Physical, amount, source, null)
        val queued = QueuedKeyGive(player.uniqueId, player.name, crate.id, amount, silent)
        val delivered = try {
            keyService.deliverPhysicalKeys(player, crate, amount, inventoryFull())
        } catch (_: EntityUnavailableException) {
            return queueUnavailable(player, queued, record.copy(queued = amount), null)
        } catch (loading: ItemPluginLoadingException) {
            return queueUnavailable(player, queued, record.copy(queued = amount), loading.plugin)
        }
        val credited = recordDelivered(record.landed(delivered), player.name, crate)
        if (!silent) tell(player, crate, delivered, credited)
        if (!credited) {
            throw IllegalStateException(
                "${delivered.virtual} key(s) that did not fit were not credited as virtual keys; the console names the command",
            )
        }
        return PhysicalGive.Delivered(delivered)
    }

    /**
     * Queues [give], with no store transaction, and its [record], for the online [player] whose thread took no task,
     * when [waitingFor] is null, or whose item plugin [waitingFor] is still loading. A failure to queue is thrown as
     * [KeysNotGivenException].
     */
    private suspend fun queueUnavailable(
        player: Player,
        give: QueuedKeyGive,
        record: KeyGiveRecord,
        waitingFor: CustomItemPlugin?,
    ): PhysicalGive {
        try {
            storage.queueKeyGive(give, record = record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            throw KeysNotGivenException("the give could not be queued: ${failure.message}").apply { initCause(failure) }
        }
        logQueued(give, waitingFor)
        deliverAfterQueue(give.uuid, waitingFor, unavailable = player.takeIf { waitingFor == null })
        return PhysicalGive.Queued(waitingFor)
    }

    /**
     * Gives the keys of [row], a queued give of [delivery] that the claim [claimId] holds, to [player], as
     * [giveDeliveries] describes, with the [KeyGiveRecord] of a give by [source].
     */
    private suspend fun giveHeld(
        player: Player,
        crate: CrateDefinition,
        row: QueuedKeyGive,
        claimId: String,
        source: KeyGiveSource,
        delivery: KeyDelivery,
    ): PhysicalGive {
        val record = record(row.uuid, player.name, crate.id, KeyType.Physical, row.amount, source, delivery.transactionId)
        val delivered = try {
            keyService.deliverPhysicalKeys(player, crate, row.amount, inventoryFull())
        } catch (_: EntityUnavailableException) {
            return requeueHeld(player, row, claimId, record, null)
        } catch (loading: ItemPluginLoadingException) {
            return requeueHeld(player, row, claimId, record, loading.plugin)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { release(row, claimId, record.copy(queued = row.amount)) }
            throw cancelled
        } catch (refused: CrateConfigException) {
            val cancelled = try {
                storage.cancelKeyDelivery(row.id, claimId, delivery)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                refused.addSuppressed(failure)
                false
            }
            if (cancelled) throw refused
            throw IllegalStateException(
                "${refused.message}; the give of crate '${crate.id}' to ${row.playerName} could not be removed, so " +
                    "it stays held and /slate audit lists it",
                refused,
            )
        }
        val settled = settle(row, claimId, delivered, record.landed(delivered))
        if (!row.silent) tell(player, crate, delivered, credited = settled)
        if (!settled && delivered.virtual > 0) {
            throw IllegalStateException(
                "${delivered.virtual} key(s) that did not fit were not credited as virtual keys; the console names the command",
            )
        }
        return PhysicalGive.Delivered(delivered)
    }

    /**
     * Gives [row], held by [claimId], back to the queue with [record] of its keys queued, after its give to [player]
     * gave nothing because the player's thread took no task, when [waitingFor] is null, or because the item plugin
     * [waitingFor] is still loading.
     *
     * @throws IllegalStateException when the row could not be given back, so it stays held
     */
    private suspend fun requeueHeld(
        player: Player,
        row: QueuedKeyGive,
        claimId: String,
        record: KeyGiveRecord,
        waitingFor: CustomItemPlugin?,
    ): PhysicalGive {
        if (!release(row, claimId, record.copy(queued = row.amount))) {
            throw IllegalStateException(
                "the give of ${row.amount} physical key(s) of crate '${row.crateId}' to ${row.playerName} gave nothing " +
                    "and could not be queued, so it stays held and /slate audit lists it",
            )
        }
        logQueued(row, waitingFor)
        deliverAfterQueue(row.uuid, waitingFor, unavailable = player.takeIf { waitingFor == null })
        return PhysicalGive.Queued(waitingFor)
    }

    /**
     * Removes [row], held by [claimId], whose give gave [delivered], with [record] in one transaction through
     * [StorageService.settleQueuedKeyGive]. Returns false, having logged it, when the row was not removed.
     */
    private suspend fun settle(row: QueuedKeyGive, claimId: String, delivered: PhysicalKeyDelivery, record: KeyGiveRecord): Boolean {
        val settled = try {
            storage.settleQueuedKeyGive(row.id, claimId, delivered.virtual, record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("keys", settleFailedMessage(row, delivered), failure)
            return false
        }
        if (!settled) LogUtil.error(settleFailedMessage(row, delivered))
        return settled
    }

    private fun logQueued(give: QueuedKeyGive, waitingFor: CustomItemPlugin?) {
        val reason = waitingFor?.let { " until ${it.plugin()} has loaded its items" } ?: ""
        LogUtil.info("Queued ${give.amount} physical key(s) of crate '${give.crateId}' for ${give.playerName} (${give.uuid})$reason")
    }

    /**
     * Delivers the queued gives of the player [playerId] once a give was queued, when the player is online, unless the
     * item plugin [waitingFor] is still loading its items. A player online as [unavailable], whose thread took no
     * task, gets them when joining again.
     */
    private fun deliverAfterQueue(playerId: UUID, waitingFor: CustomItemPlugin?, unavailable: Player?) {
        if (waitingFor != null && loading(waitingFor)) return
        val player = onlinePlayer(playerId) ?: return
        if (player !== unavailable) deliverQueued(player)
    }

    /** Builds a key item of [crate] for [player] through [buildKey], and gives what that tells of the give. */
    private suspend fun tryBuildKey(player: Player, crate: CrateDefinition): KeyBuild = try {
        buildKey(player, crate)
        KeyBuild.Built
    } catch (_: EntityUnavailableException) {
        KeyBuild.Waiting(null)
    } catch (loading: ItemPluginLoadingException) {
        KeyBuild.Waiting(loading.plugin)
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        KeyBuild.Refused(failure)
    }

    /** What building a key item before a give told. */
    private sealed interface KeyBuild {
        /** The key was built on the player's thread. */
        data object Built : KeyBuild

        /** The player's thread took no task, when [plugin] is null, or the item plugin [plugin] is still loading. */
        data class Waiting(val plugin: CustomItemPlugin?) : KeyBuild

        /** The key cannot be built, as [failure] says. */
        data class Refused(val failure: Exception) : KeyBuild
    }

    /**
     * Writes [record] of a give that gave its keys and credits its [KeyGiveRecord.virtual] virtual keys of [crate] in
     * one transaction. Returns false, having logged the command that gives them again, when that fails with virtual
     * keys to credit, and true, having logged the failure, when it fails with none.
     */
    private suspend fun recordDelivered(record: KeyGiveRecord, playerName: String, crate: CrateDefinition): Boolean {
        return try {
            storage.recordKeyGive(record)
            true
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (record.virtual > 0) {
                LogUtil.error("keys", notCreditedMessage(playerName, record.uuid, crate.id, record.virtual), failure)
                false
            } else {
                LogUtil.error(
                    "storage",
                    "Could not write the give of ${record.amount} physical key(s) of crate '${crate.id}' to $playerName " +
                        "(${record.uuid}) for /slate audit; the keys were given",
                    failure,
                )
                true
            }
        }
    }

    /**
     * A record of a give by [source] on this server of [amount] keys of [keyType] of [crateId] to [playerId], named
     * [playerName], with the store transaction [transactionId], that has not given any key yet.
     */
    private fun record(
        playerId: UUID,
        playerName: String?,
        crateId: String,
        keyType: KeyType,
        amount: Int,
        source: KeyGiveSource,
        transactionId: String?,
    ) = KeyGiveRecord(playerId, playerName, crateId, keyType, amount, source, transactionId, serverId = identity.serverId)

    /** This record with the keys of [delivered] placed, dropped and credited as virtual keys. */
    private fun KeyGiveRecord.landed(delivered: PhysicalKeyDelivery) = copy(
        placed = delivered.given,
        dropped = delivered.dropped,
        droppedAt = delivered.droppedAt,
        virtual = delivered.virtual,
    )

    private suspend fun deliver(player: Player) {
        val playerId = player.uniqueId
        val claimId = identity.newClaimId()
        val taken = try {
            if (!storage.hasQueuedKeyGives(playerId)) return
            storage.takeQueuedKeyGives(playerId, claimId, identity.serverId)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error("keys", "Could not read the queued physical key gives of ${player.name} ($playerId)", failure)
            return
        }
        for ((index, give) in taken.withIndex()) {
            val next = try {
                deliverOne(player, give, claimId)
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { taken.drop(index + 1).forEach { release(it, claimId) } }
                throw cancelled
            }
            if (!next) {
                withContext(NonCancellable) { taken.drop(index + 1).forEach { release(it, claimId) } }
                deliverAfterQueue(playerId, null, unavailable = player)
                return
            }
        }
    }

    /**
     * Delivers the queued [give] held by [claimId] to [player]. Returns false when the player's thread took no task,
     * so the rows after it are given back too.
     */
    private suspend fun deliverOne(player: Player, give: QueuedKeyGive, claimId: String): Boolean {
        val crate = crates(give.crateId)
        if (crate == null) {
            LogUtil.warn(
                "Queued physical key(s) of crate '${give.crateId}' for ${give.playerName} were not given: the crate is " +
                    "not loaded. They stay queued",
            )
            release(give, claimId)
            return true
        }
        val delivered = try {
            keyService.deliverPhysicalKeys(player, crate, give.amount, inventoryFull())
        } catch (_: EntityUnavailableException) {
            release(give, claimId)
            return false
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { release(give, claimId) }
            throw cancelled
        } catch (loading: ItemPluginLoadingException) {
            LogUtil.info(
                "Queued physical key(s) of crate '${crate.id}' for ${give.playerName} wait until " +
                    "${loading.plugin.plugin()} has loaded its items",
            )
            release(give, claimId)
            return true
        } catch (refused: CrateConfigException) {
            LogUtil.warn(
                "Queued physical key(s) of crate '${crate.id}' for ${give.playerName} were not given: " +
                    "${refused.message}. They stay queued",
            )
            release(give, claimId)
            return true
        } catch (failure: Exception) {
            LogUtil.error(
                "keys",
                "Giving ${give.amount} queued physical key(s) of crate '${crate.id}' to ${give.playerName} " +
                    "(${give.uuid}) failed and may have given some; the give is not run again and /slate audit lists it",
                failure,
            )
            return true
        }
        val record = record(
            give.uuid,
            give.playerName,
            give.crateId,
            KeyType.Physical,
            give.amount,
            KeyGiveSource.OFFLINE_DELIVERY,
            give.transactionId,
        ).landed(delivered)
        val settled = settle(give, claimId, delivered, record)
        if (!give.silent) tell(player, crate, delivered, credited = settled)
        return true
    }

    private fun settleFailedMessage(give: QueuedKeyGive, delivered: PhysicalKeyDelivery): String {
        val base = "The queued give of ${give.amount} physical key(s) of crate '${give.crateId}' to ${give.playerName} " +
            "(${give.uuid}) was given and its row could not be removed, so it is not run again and /slate audit lists it"
        return if (delivered.virtual > 0) "$base. ${notCreditedMessage(give.playerName, give.uuid, give.crateId, delivered.virtual)}" else base
    }

    /**
     * Gives the row of [give] back to the queue, with [record] when not null, and returns whether it did. A failure is
     * logged, after which the row stays held.
     */
    private suspend fun release(give: QueuedKeyGive, claimId: String, record: KeyGiveRecord? = null): Boolean {
        return try {
            storage.releaseQueuedKeyGive(give.id, claimId, record)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            LogUtil.error(
                "keys",
                "Could not give the queued physical key(s) of crate '${give.crateId}' for ${give.playerName} " +
                    "(${give.uuid}) back to the queue; /slate audit lists them",
                failure,
            )
            false
        }
    }

    /**
     * Tells [player] what of a give of keys of [crate] arrived: the keys put in the inventory, those dropped and, when
     * [credited], those credited as virtual keys.
     */
    private fun tell(player: Player, crate: CrateDefinition, delivered: PhysicalKeyDelivery, credited: Boolean) {
        if (delivered.given > 0) notify(player, MessageKeys.KEYS_PHYSICAL_RECEIVED, values(crate, delivered.given))
        if (delivered.dropped > 0) notify(player, MessageKeys.KEYS_PHYSICAL_DROPPED, values(crate, delivered.dropped))
        if (credited && delivered.virtual > 0) {
            notify(player, MessageKeys.KEYS_OVERFLOW_VIRTUAL, values(crate, delivered.virtual))
        }
    }

    private fun values(crate: CrateDefinition, amount: Int): Map<String, Any?> =
        mapOf("amount" to amount, "crate" to OwnerText(crate.name), "crate_id" to crate.id)

    private fun notCreditedMessage(playerName: String, playerId: UUID, crateId: String, amount: Int): String =
        "$amount physical key(s) of crate '$crateId' that did not fit in the inventory of $playerName ($playerId) " +
            "were not credited as virtual keys; give them with /slate key give $playerId $crateId $amount --virtual"
}
