package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.platform.CommandHelpers

object AdminPityCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("pity")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_PITY))
            .then(
                Commands.literal("get")
                    .then(
                        Commands.argument("player", StringArgumentType.word())
                            .suggests { context, builder ->
                                CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender))
                            }
                            .then(
                                Commands.argument("crate", StringArgumentType.word())
                                    .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                                    .executes { context ->
                                        val sender = context.source.sender
                                        val playerName = StringArgumentType.getString(context, "player")
                                        val crate = StringArgumentType.getString(context, "crate")
                                        val target = CommandHelpers.target(Bukkit.getServer(), playerName)
                                        if (target == null) {
                                            CommandMessages.chat(sender, MessageKeys.ADMIN_PITY_UNKNOWN_PLAYER, mapOf("player" to playerName))
                                            return@executes 0
                                        }
                                        val storage = SlateAPI.storageService()
                                        val scope = SlateAPI.pluginScope()
                                        if (storage == null || scope == null) {
                                            CommandMessages.notInitialized(sender)
                                            return@executes 0
                                        }
                                        scope.launch {
                                            val count = storage.getPityCount(target.uniqueId, crate)
                                            CommandMessages.dispatchForSender(sender) {
                                                CommandMessages.chat(
                                                    sender,
                                                    MessageKeys.ADMIN_PITY_GET_RESULT,
                                                    mapOf("player" to (target.name ?: playerName), "crate" to crate, "count" to count),
                                                )
                                            }
                                        }
                                        Command.SINGLE_SUCCESS
                                    },
                            ),
                    ),
            )
            .then(
                Commands.literal("reset")
                    .then(
                        Commands.argument("player", StringArgumentType.word())
                            .suggests { context, builder ->
                                CommandHelpers.suggest(builder, CommandCandidates.playerNames(context.source.sender))
                            }
                            .then(
                                Commands.argument("crate", StringArgumentType.word())
                                    .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                                    .executes { context ->
                                        val sender = context.source.sender
                                        val playerName = StringArgumentType.getString(context, "player")
                                        val crate = StringArgumentType.getString(context, "crate")
                                        val target = CommandHelpers.target(Bukkit.getServer(), playerName)
                                        if (target == null) {
                                            CommandMessages.chat(sender, MessageKeys.ADMIN_PITY_UNKNOWN_PLAYER, mapOf("player" to playerName))
                                            return@executes 0
                                        }
                                        val storage = SlateAPI.storageService()
                                        val scope = SlateAPI.pluginScope()
                                        if (storage == null || scope == null) {
                                            CommandMessages.notInitialized(sender)
                                            return@executes 0
                                        }
                                        scope.launch {
                                            storage.setPityCount(target.uniqueId, crate, 0)
                                            CommandMessages.dispatchForSender(sender) {
                                                CommandMessages.chat(
                                                    sender,
                                                    MessageKeys.ADMIN_PITY_RESET_RESULT,
                                                    mapOf("player" to (target.name ?: playerName), "crate" to crate),
                                                )
                                            }
                                        }
                                        Command.SINGLE_SUCCESS
                                    },
                            ),
                    ),
            )
            .build()
}
