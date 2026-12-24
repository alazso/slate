package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.jetbrains.annotations.VisibleForTesting
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.key.KeyGiveAll
import so.alaz.slate.key.KeyType
import so.alaz.slate.key.KeyGives
import so.alaz.slate.key.KeysNotGivenException
import so.alaz.slate.key.PhysicalGive
import so.alaz.slate.storage.KeyDelivery
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateText
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.platform.EntityUnavailableException

object KeyCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("key")
            .then(giveNode())
            .then(giveAllNode())
            .then(takeNode())
            .then(setNode())
            .then(clearNode())
            .then(balanceNode())
            .build()

    private fun giveNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("give")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_GIVE))
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { context, builder -> CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender)) }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .then(
                                Commands.argument("amount", IntegerArgumentType.integer(1))
                                    .executes { context -> mutate(context, MutationType.GIVE, null) }
                                    .then(
                                        Commands.argument("flags", StringArgumentType.greedyString())
                                            .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_GIVE_FLAGS) }
                                            .executes { context -> mutate(context, MutationType.GIVE, StringArgumentType.getString(context, "flags")) },
                                    ),
                            ),
                    ),
            )
            .build()

    private fun giveAllNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("give-all")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_GIVE_ALL))
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                    .then(
                        Commands.argument("amount", IntegerArgumentType.integer(1))
                            .executes { context -> giveAll(context, null) }
                            .then(
                                Commands.argument("flags", StringArgumentType.greedyString())
                                    .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_GIVE_FLAGS) }
                                    .executes { context -> giveAll(context, StringArgumentType.getString(context, "flags")) },
                            ),
                    ),
            )
            .build()

    private fun takeNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("take")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_TAKE))
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { context, builder -> CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender)) }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .then(
                                Commands.argument("amount", IntegerArgumentType.integer(1))
                                    .executes { context -> mutate(context, MutationType.TAKE, null) }
                                    .then(
                                        Commands.argument("flags", StringArgumentType.greedyString())
                                            .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_MUTATION_FLAGS) }
                                            .executes { context -> mutate(context, MutationType.TAKE, StringArgumentType.getString(context, "flags")) },
                                    ),
                            ),
                    ),
            )
            .build()

    private fun setNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("set")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_SET))
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { context, builder -> CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender)) }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .then(
                                Commands.argument("amount", IntegerArgumentType.integer(0))
                                    .executes { context -> mutate(context, MutationType.SET, null) }
                                    .then(
                                        Commands.argument("flags", StringArgumentType.greedyString())
                                            .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_MUTATION_FLAGS) }
                                            .executes { context -> mutate(context, MutationType.SET, StringArgumentType.getString(context, "flags")) },
                                    ),
                            ),
                    ),
            )
            .build()

    private fun clearNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("clear")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_CLEAR))
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { context, builder -> CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender)) }
                    .executes { context -> clear(context, null, null) }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .executes { context -> clear(context, StringArgumentType.getString(context, "crate"), null) }
                            .then(
                                Commands.argument("flags", StringArgumentType.greedyString())
                                    .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_CLEAR_FLAGS) }
                                    .executes { context ->
                                        clear(context, StringArgumentType.getString(context, "crate"), StringArgumentType.getString(context, "flags"))
                                    },
                            ),
                    )
                    .then(
                        Commands.argument("flags", StringArgumentType.greedyString())
                            .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_CLEAR_FLAGS) }
                            .executes { context -> clear(context, null, StringArgumentType.getString(context, "flags")) },
                    ),
            )
            .build()

    private fun balanceNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("balance")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_KEY_BALANCE))
            .then(
                Commands.argument("player", StringArgumentType.word())
                    .suggests { context, builder -> CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender)) }
                    .executes { context -> balance(context, null) }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .executes { context -> balance(context, StringArgumentType.getString(context, "crate")) },
                    ),
            )
            .build()

    /** Finds the UUID of a player name the server has not cached, for a virtual give. */
    @VisibleForTesting
    @Volatile
    internal var playerLookup: PlayerLookup = PlayerLookup.PAPER

    private fun mutate(context: CommandContext<CommandSourceStack>, type: MutationType, rawFlags: String?): Int {
        val sender = context.source.sender
        val playerArg = StringArgumentType.getString(context, "player")
        val crateId = StringArgumentType.getString(context, "crate")
        val amount = IntegerArgumentType.getInteger(context, "amount")
        val flags = CommandFlagUtil.tokenize(rawFlags)
        val reason = CommandFlagUtil.extractReason(rawFlags)
        val silent = CommandFlagUtil.hasFlag(flags, "--silent")
        val usePhysical = CommandFlagUtil.hasFlag(flags, "--physical")
        val useVirtual = CommandFlagUtil.hasFlag(flags, "--virtual") || !usePhysical
        if (usePhysical && useVirtual && CommandFlagUtil.hasFlag(flags, "--virtual")) {
            CommandMessages.chat(sender, MessageKeys.KEYS_BAD_MODE)
            return 0
        }
        val transactionId = CommandFlagUtil.extractValue(rawFlags, TRANSACTION_FLAG)
        if (transactionId != null && type != MutationType.GIVE) {
            CommandMessages.chat(sender, MessageKeys.KEYS_TRANSACTION_GIVE_ONLY)
            return 0
        }
        if (transactionId != null && !KeyDelivery.isValidTransactionId(transactionId)) {
            CommandMessages.chat(sender, MessageKeys.KEYS_TRANSACTION_INVALID, mapOf("max" to KeyDelivery.MAX_TRANSACTION_ID_LENGTH))
            return 0
        }

        val target = CommandHelpers.target(Bukkit.getServer(), playerArg)
        val lookUp = target == null && type == MutationType.GIVE && PlayerLookup.isPlayerName(playerArg)
        if (target == null && !lookUp) {
            CommandMessages.chat(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND)
            return 0
        }

        val crateManager = SlateAPI.crateManager()
        val crate = crateManager?.byId(crateId)
        if (crate == null) {
            CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }

        val scope = SlateAPI.pluginScope()
        val keyService = SlateAPI.keyService()
        val keyGives = SlateAPI.plugin()?.keyGives
        if (scope == null || keyService == null || keyGives == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        val report = Report(sender, type, crateId, transactionId, reason)
        val give = Give(keyGives, transactionId, crate, amount, silent)

        if (target == null) {
            scope.launch {
                val uuid = lookUpPlayer(playerArg)
                if (uuid == null) {
                    CommandMessages.dispatchForSender(sender) { CommandMessages.chat(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND) }
                    return@launch
                }
                val result = runCatching {
                    if (usePhysical) give.queuePhysical(uuid, playerArg) else give.virtual(uuid, playerArg, playerArg)
                }
                report.send(playerArg, physical = usePhysical, result)
            }
            return Command.SINGLE_SUCCESS
        }
        val targetUuid = target.uniqueId
        val knownName = target.name ?: playerArg.takeIf { PlayerLookup.isPlayerName(it) }
        val physicalTarget = if (usePhysical) Bukkit.getPlayer(targetUuid) else null

        if (usePhysical && type == MutationType.GIVE) {
            val targetName = physicalTarget?.name ?: target.name ?: playerArg
            scope.launch {
                val result = runCatching {
                    if (physicalTarget != null) give.physical(physicalTarget) else give.queuePhysical(targetUuid, targetName)
                }
                report.send(targetName, physical = true, result)
            }
            return Command.SINGLE_SUCCESS
        }
        val inputError = when {
            usePhysical && physicalTarget == null -> PHYSICAL_TARGET_OFFLINE
            usePhysical && type == MutationType.SET -> "Physical set mode is not supported. Use take/give."
            else -> null
        }
        if (inputError != null) {
            CommandMessages.chat(
                sender,
                MessageKeys.KEYS_OPERATION_FAILED,
                mapOf("operation" to type.name.lowercase(), "error" to inputError),
            )
            return 0
        }

        scope.launch {
            val result = runCatching {
                if (physicalTarget != null) {
                    val removed = keyService.takePhysicalKeys(physicalTarget, crate, amount)
                    GiveOutcome.Done("Removed $removed/$amount physical key(s) for '$crateId' from ${physicalTarget.name}.")
                } else {
                    when (type) {
                        MutationType.GIVE -> give.virtual(targetUuid, playerArg, knownName)

                        MutationType.TAKE -> {
                            keyService.takeVirtualKeys(targetUuid, crateId, amount)
                            GiveOutcome.Done("Removed up to $amount virtual key(s) for '$crateId' from $playerArg.")
                        }

                        MutationType.SET -> {
                            keyService.setVirtualKeys(targetUuid, crateId, amount)
                            GiveOutcome.Done("Set virtual key(s) for '$crateId' on $playerArg to $amount.")
                        }
                    }
                }
            }
            report.send(physicalTarget?.name ?: playerArg, physical = physicalTarget != null, result)
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * A give of [amount] keys of [crate] that tells the player what arrived unless [silent], recorded for
     * `/slate audit` as a give of [KeyGiveSource.STORE] with [transactionId] and of [KeyGiveSource.COMMAND] without
     * one. With [transactionId], the give gives nothing when that transaction already gave keys of the crate to the
     * player.
     */
    private class Give(
        private val keyGives: KeyGives,
        private val transactionId: String?,
        private val crate: CrateDefinition,
        private val amount: Int,
        private val silent: Boolean,
    ) {
        private val source = if (transactionId == null) KeyGiveSource.COMMAND else KeyGiveSource.STORE

        /** Gives virtual keys to [uuid], shown to the sender as [playerName] and recorded with the name [knownName]. */
        suspend fun virtual(uuid: UUID, playerName: String, knownName: String?): GiveOutcome {
            val delivery = transactionId?.let { KeyDelivery(it, uuid, crate.id, amount, KeyType.Virtual) }
            if (!keyGives.giveVirtual(uuid, knownName, crate, amount, silent, source, delivery)) return GiveOutcome.Repeated
            return GiveOutcome.Done("Granted $amount virtual key(s) for '${crate.id}' to $playerName.")
        }

        /** Gives physical keys to the online [player], or queues them when the player's thread takes no task. */
        suspend fun physical(player: Player): GiveOutcome {
            val name = player.name
            return when (val given = keyGives.givePhysical(player, crate, amount, silent, source, delivery(player.uniqueId))) {
                is PhysicalGive.Delivered -> {
                    val delivered = given.delivery
                    val overflow = listOfNotNull(
                        "${delivered.dropped} dropped at their feet".takeIf { delivered.dropped > 0 },
                        "${delivered.virtual} credited as virtual keys".takeIf { delivered.virtual > 0 },
                    )
                    val rest = if (overflow.isEmpty()) "" else " The inventory was full: ${overflow.joinToString(", ")}."
                    GiveOutcome.Done("Granted ${delivered.given}/$amount physical key(s) for '${crate.id}' to $name.$rest")
                }

                is PhysicalGive.Queued -> GiveOutcome.Done(
                    given.waitingFor?.let {
                        "Queued $amount physical key(s) for '${crate.id}' for $name until ${it.plugin()} has loaded its " +
                            "items; they are given then."
                    } ?: queuedMessage(name),
                )

                PhysicalGive.Repeated -> GiveOutcome.Repeated
            }
        }

        /** Queues physical keys for the offline player [uuid], named [playerName], given when the player is online. */
        suspend fun queuePhysical(uuid: UUID, playerName: String): GiveOutcome =
            if (keyGives.queue(uuid, playerName, crate, amount, silent, source, delivery(uuid))) {
                GiveOutcome.Done(queuedMessage(playerName))
            } else {
                GiveOutcome.Repeated
            }

        private fun delivery(uuid: UUID): KeyDelivery? =
            transactionId?.let { KeyDelivery(it, uuid, crate.id, amount, KeyType.Physical) }

        private fun queuedMessage(playerName: String): String =
            "Queued $amount physical key(s) for '${crate.id}' for $playerName; they are given when $playerName is online."
    }

    /**
     * Gives keys to the players online when the command runs, in batches through [KeyGiveAll] in a coroutine of the
     * plugin scope, and tells the sender what it did once every batch has ended.
     */
    private fun giveAll(context: CommandContext<CommandSourceStack>, rawFlags: String?): Int {
        val sender = context.source.sender
        val crateId = StringArgumentType.getString(context, "crate")
        val amount = IntegerArgumentType.getInteger(context, "amount")
        val flags = CommandFlagUtil.tokenize(rawFlags)
        val reason = CommandFlagUtil.extractReason(rawFlags)
        val silent = CommandFlagUtil.hasFlag(flags, "--silent")
        val usePhysical = CommandFlagUtil.hasFlag(flags, "--physical")
        if (usePhysical && CommandFlagUtil.hasFlag(flags, "--virtual")) {
            CommandMessages.chat(sender, MessageKeys.KEYS_BAD_MODE)
            return 0
        }
        val transactionId = CommandFlagUtil.extractValue(rawFlags, TRANSACTION_FLAG)
        if (transactionId != null && !KeyDelivery.isValidTransactionId(transactionId)) {
            CommandMessages.chat(sender, MessageKeys.KEYS_TRANSACTION_INVALID, mapOf("max" to KeyDelivery.MAX_TRANSACTION_ID_LENGTH))
            return 0
        }
        val crate = SlateAPI.crateManager()?.byId(crateId)
        if (crate == null) {
            CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }
        val scope = SlateAPI.pluginScope()
        val storage = SlateAPI.storageService()
        val keyGives = SlateAPI.plugin()?.keyGives
        if (scope == null || storage == null || keyGives == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        val players = Bukkit.getOnlinePlayers().toList()
        if (players.isEmpty()) {
            CommandMessages.chat(sender, MessageKeys.KEYS_GIVE_ALL_NOBODY)
            return 0
        }
        val giveAll = KeyGiveAll(storage, keyGives)
        val type = if (usePhysical) "physical" else "virtual"
        scope.launch {
            val result = runCatching {
                if (usePhysical) {
                    giveAll.givePhysical(players, crate, amount, silent, transactionId)
                } else {
                    giveAll.giveVirtual(players, crate, amount, silent, transactionId)
                }
            }
            result.onSuccess { done ->
                LogUtil.info(
                    "give-all of $amount $type key(s) of crate '${crate.id}'" +
                        (transactionId?.let { " with transaction $it" } ?: "") +
                        ": ${done.given} of ${done.players} player(s) given, ${done.queued} queued, " +
                        "${done.repeated} already given, ${done.failed} failed",
                )
            }
            result.exceptionOrNull()?.let { failure ->
                if (failure !is CancellationException) LogUtil.error("keys", "give-all of keys of crate '${crate.id}' failed", failure)
            }
            CommandMessages.dispatchForSender(sender) {
                result.onSuccess { done ->
                    CommandMessages.chat(
                        sender,
                        MessageKeys.KEYS_GIVE_ALL_RESULT,
                        mapOf(
                            "amount" to amount,
                            "type" to type,
                            "crate" to crate.id,
                            "players" to done.players,
                            "given" to done.given,
                            "queued" to done.queued,
                            "repeated" to done.repeated,
                            "failed" to done.failed,
                            "suffix" to reasonSuffix(reason),
                        ),
                    )
                    done.failure?.let { failure ->
                        CommandMessages.chat(
                            sender,
                            MessageKeys.KEYS_GIVE_ALL_FAILURES,
                            mapOf("failed" to done.failed, "error" to failure),
                        )
                    }
                }.onFailure { error ->
                    CommandMessages.chat(
                        sender,
                        MessageKeys.KEYS_OPERATION_FAILED,
                        mapOf("operation" to "give-all", "error" to (error.message ?: "unknown error")),
                    )
                }
            }
        }
        return Command.SINGLE_SUCCESS
    }

    /** The UUID [playerLookup] finds for [name] on a thread of [Dispatchers.IO], or null when none is found or it fails. */
    private suspend fun lookUpPlayer(name: String): UUID? = try {
        withContext(Dispatchers.IO) { playerLookup.uuidOf(name) }
    } catch (failure: Exception) {
        if (failure is CancellationException) throw failure
        LogUtil.warn("Could not look up the UUID of player $name: ${failure.message}")
        null
    }

    /** What a key give, take or set did: [Done] with the message for the sender, or [Repeated] for a repeated transaction. */
    private sealed interface GiveOutcome {
        data class Done(val message: String) : GiveOutcome

        data object Repeated : GiveOutcome
    }

    /** Logs a failed key operation and tells the sender how it ended, on the sender's thread. */
    private class Report(
        private val sender: CommandSender,
        private val type: MutationType,
        private val crateId: String,
        private val transactionId: String?,
        private val reason: String?,
    ) {
        fun send(playerName: String, physical: Boolean, result: Result<GiveOutcome>) {
            val failure = result.exceptionOrNull()
            if (
                failure != null &&
                failure !is CancellationException &&
                failure !is CrateConfigException &&
                failure !is EntityUnavailableException &&
                failure !is KeysNotGivenException
            ) {
                val operation = type.name.lowercase()
                if (physical) {
                    LogUtil.error("keys", "Failed to $operation physical keys of crate $crateId", failure)
                } else {
                    LogUtil.error("storage", "Failed to $operation virtual keys of crate $crateId", failure)
                }
            }
            CommandMessages.dispatchForSender(sender) {
                result.onSuccess { outcome ->
                    val suffix = reasonSuffix(reason)
                    when (outcome) {
                        is GiveOutcome.Done -> {
                            val key = when (type) {
                                MutationType.GIVE -> MessageKeys.KEYS_GIVE_SUCCESS
                                MutationType.TAKE -> MessageKeys.KEYS_TAKE_SUCCESS
                                MutationType.SET -> MessageKeys.KEYS_SET_SUCCESS
                            }
                            CommandMessages.chat(sender, key, mapOf("message" to outcome.message, "suffix" to suffix))
                        }

                        GiveOutcome.Repeated -> CommandMessages.chat(
                            sender,
                            MessageKeys.KEYS_GIVE_REPEATED,
                            mapOf("transaction" to transactionId, "player" to playerName, "crate" to crateId, "suffix" to suffix),
                        )
                    }
                }.onFailure { error ->
                    if (physical && error is CrateConfigException) {
                        CommandMessages.chat(
                            sender,
                            MessageKeys.KEYS_PHYSICAL_NOT_BUILT,
                            mapOf("crate" to crateId, "player" to playerName, "error" to (error.message ?: "unknown error")),
                        )
                    } else {
                        CommandMessages.chat(
                            sender,
                            MessageKeys.KEYS_OPERATION_FAILED,
                            mapOf("operation" to type.name.lowercase(), "error" to (error.message ?: "unknown error")),
                        )
                    }
                }
            }
        }
    }

    private fun clear(context: CommandContext<CommandSourceStack>, crateId: String?, rawFlags: String?): Int {
        val sender = context.source.sender
        val playerArg = StringArgumentType.getString(context, "player")
        val flags = CommandFlagUtil.tokenize(rawFlags)
        if (!CommandFlagUtil.hasFlag(flags, "--confirm")) {
            CommandMessages.chat(sender, MessageKeys.KEYS_CLEAR_CONFIRM_REQUIRED)
            return 0
        }
        val reason = CommandFlagUtil.extractReason(rawFlags)
        val targetUuid = CommandHelpers.target(Bukkit.getServer(), playerArg)?.uniqueId
        if (targetUuid == null) {
            CommandMessages.chat(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND)
            return 0
        }

        val crateManager = SlateAPI.crateManager()
        val keyService = SlateAPI.keyService()
        val scope = SlateAPI.pluginScope()
        if (crateManager == null || keyService == null || scope == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }

        val crates = if (crateId == null) crateManager.all().map { it.id } else listOf(crateId)
        if (crateId != null && crateManager.byId(crateId) == null) {
            CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }

        scope.launch {
            crates.forEach { id -> keyService.setVirtualKeys(targetUuid, id, 0) }
            CommandMessages.dispatchForSender(sender) {
                val suffix = reasonSuffix(reason)
                val target = crateId ?: "all crates"
                CommandMessages.chat(
                    sender,
                    MessageKeys.KEYS_CLEAR_SUCCESS,
                    mapOf("player" to playerArg, "target" to target, "suffix" to suffix),
                )
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun balance(context: CommandContext<CommandSourceStack>, crateId: String?): Int {
        val sender = context.source.sender
        val playerArg = StringArgumentType.getString(context, "player")
        val targetUuid = CommandHelpers.target(Bukkit.getServer(), playerArg)?.uniqueId
        if (targetUuid == null) {
            CommandMessages.chat(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND)
            return 0
        }
        val scope = SlateAPI.pluginScope()
        val keyService = SlateAPI.keyService()
        val crateManager = SlateAPI.crateManager()
        if (scope == null || keyService == null || crateManager == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        scope.launch {
            if (crateId != null) {
                val crate = crateManager.byId(crateId)
                if (crate == null) {
                    CommandMessages.dispatchForSender(sender) {
                        CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                    }
                    return@launch
                }
                val amount = keyService.getVirtualKeys(targetUuid, crate.id)
                CommandMessages.dispatchForSender(sender) {
                    CommandMessages.chat(sender, MessageKeys.KEYS_BALANCE_SINGLE, mapOf("player" to playerArg, "amount" to amount, "crate" to crate.id))
                }
                return@launch
            }

            var total = 0
            val parts = mutableListOf<String>()
            for (crate in crateManager.all().sortedBy { it.id }) {
                val amount = keyService.getVirtualKeys(targetUuid, crate.id)
                if (amount > 0) parts += "${crate.id}:$amount"
                total += amount
            }
            val breakdown = parts.joinToString(", ").ifBlank { "none" }
            CommandMessages.dispatchForSender(sender) {
                CommandMessages.chat(sender, MessageKeys.KEYS_BALANCE_TOTAL, mapOf("player" to playerArg, "total" to total, "breakdown" to breakdown))
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private enum class MutationType {
        GIVE,
        TAKE,
        SET,
    }

    private const val TRANSACTION_FLAG = "--transaction"

    private const val PHYSICAL_TARGET_OFFLINE = "Target must be online for physical key operations."

    private fun reasonSuffix(reason: String?): Component =
        reason?.let { SlateText.code(" <gray>reason=<reason></gray>", mapOf("reason" to it)) } ?: Component.empty()
}
