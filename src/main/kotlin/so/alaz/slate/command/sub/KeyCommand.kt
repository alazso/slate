package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.key.PhysicalKeyGive
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateText
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.platform.EntityUnavailableException

object KeyCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("key")
            .then(giveNode())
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
                                            .suggests { _, builder -> CommandCandidates.suggestFlags(builder, CommandCandidates.KEY_MUTATION_FLAGS) }
                                            .executes { context -> mutate(context, MutationType.GIVE, StringArgumentType.getString(context, "flags")) },
                                    ),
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

        val target = CommandHelpers.target(Bukkit.getServer(), playerArg)
        if (target == null) {
            CommandMessages.chat(sender, MessageKeys.KEYS_PLAYER_NOT_FOUND)
            return 0
        }
        val targetUuid = target.uniqueId

        val crateManager = SlateAPI.crateManager()
        val crate = crateManager?.byId(crateId)
        if (crate == null) {
            CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }

        val scope = SlateAPI.pluginScope()
        val keyService = SlateAPI.keyService()
        val heldKeyGives = SlateAPI.plugin()?.heldKeyGives
        if (scope == null || keyService == null || heldKeyGives == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }

        val physicalTarget = if (usePhysical) Bukkit.getPlayer(targetUuid) else null
        if (usePhysical && physicalTarget == null && type == MutationType.GIVE) {
            val targetName = target.name ?: playerArg
            val held = heldKeyGives.holdForOffline(targetUuid, targetName, crate, amount)
            if (held != null) {
                CommandMessages.chat(
                    sender,
                    MessageKeys.KEYS_GIVE_SUCCESS,
                    mapOf(
                        "message" to "Holding $amount physical key(s) for '$crateId' for $targetName until " +
                            "${held.plugin.plugin()} has loaded its items and $targetName is online; they are given then.",
                        "suffix" to reasonSuffix(reason),
                    ),
                )
                return Command.SINGLE_SUCCESS
            }
        }
        val inputError = when {
            usePhysical && physicalTarget == null -> "Target must be online for physical key operations."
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
                    if (type == MutationType.GIVE) {
                        when (val give = heldKeyGives.give(physicalTarget, crate, amount)) {
                            is PhysicalKeyGive.Given ->
                                "Granted ${give.given}/$amount physical key(s) for '$crateId' to ${physicalTarget.name}."
                            is PhysicalKeyGive.Held ->
                                "Holding $amount physical key(s) for '$crateId' for ${physicalTarget.name} until " +
                                    "${give.plugin.plugin()} has loaded its items; they are given then."
                        }
                    } else {
                        val removed = keyService.takePhysicalKeys(physicalTarget, crate, amount)
                        "Removed $removed/$amount physical key(s) for '$crateId' from ${physicalTarget.name}."
                    }
                } else {
                    when (type) {
                        MutationType.GIVE -> {
                            keyService.giveVirtualKeys(targetUuid, crateId, amount, silent = silent)
                            "Granted $amount virtual key(s) for '$crateId' to $playerArg."
                        }

                        MutationType.TAKE -> {
                            keyService.takeVirtualKeys(targetUuid, crateId, amount)
                            "Removed up to $amount virtual key(s) for '$crateId' from $playerArg."
                        }

                        MutationType.SET -> {
                            keyService.setVirtualKeys(targetUuid, crateId, amount)
                            "Set virtual key(s) for '$crateId' on $playerArg to $amount."
                        }
                    }
                }
            }
            val failure = result.exceptionOrNull()
            if (
                failure != null &&
                failure !is CancellationException &&
                failure !is CrateConfigException &&
                failure !is EntityUnavailableException
            ) {
                val operation = type.name.lowercase()
                if (physicalTarget != null) {
                    LogUtil.error("keys", "Failed to $operation physical keys of crate $crateId", failure)
                } else {
                    LogUtil.error("storage", "Failed to $operation virtual keys of crate $crateId", failure)
                }
            }
            CommandMessages.dispatchForSender(sender) {
                result.onSuccess { message ->
                    val suffix = reasonSuffix(reason)
                    val key = when (type) {
                        MutationType.GIVE -> MessageKeys.KEYS_GIVE_SUCCESS
                        MutationType.TAKE -> MessageKeys.KEYS_TAKE_SUCCESS
                        MutationType.SET -> MessageKeys.KEYS_SET_SUCCESS
                    }
                    CommandMessages.chat(
                        sender,
                        key,
                        mapOf("message" to message, "suffix" to suffix),
                    )
                }.onFailure { error ->
                    CommandMessages.chat(
                        sender,
                        MessageKeys.KEYS_OPERATION_FAILED,
                        mapOf("operation" to type.name.lowercase(), "error" to (error.message ?: "unknown error")),
                    )
                }
            }
        }
        return Command.SINGLE_SUCCESS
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

    private fun reasonSuffix(reason: String?): Component =
        reason?.let { SlateText.code(" <gray>reason=<reason></gray>", mapOf("reason" to it)) } ?: Component.empty()
}
