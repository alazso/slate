package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import java.util.concurrent.CompletionException
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.launch
import org.bukkit.Material
import org.bukkit.attribute.Attribute
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.persistence.PersistentDataType
import so.alaz.slate.SlateKeys
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.diagnostics.SupportFile
import so.alaz.slate.diagnostics.SupportSources
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.toItemBuildRequest
import so.alaz.slate.key.PhysicalKeyUtil
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.probability.ProbabilityVariableService
import so.alaz.slate.scheduler.ServerPlatform
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.slate.util.WorldRestrictionUtil
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.platform.DiagnosticFile
import so.alaz.taffy.platform.EntityUnavailableException

object DebugCommand {
    /** The source under which a failed support file write is reported. */
    private const val DUMP_SOURCE = "debug.dump"

    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("debug")
            .then(
                Commands.literal("helditem")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_ITEM))
                    .executes { context ->
                        val player = context.source.sender as? Player
                        if (player == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla debug helditem"))
                            return@executes 0
                        }
                        val item = player.inventory.itemInMainHand
                        if (item.type == Material.AIR) {
                            CommandMessages.chat(player, MessageKeys.DEBUG_HELDITEM_EMPTY)
                            return@executes 0
                        }
                        CommandMessages.chat(
                            player,
                            MessageKeys.DEBUG_HELDITEM_HEADER,
                            mapOf("type" to item.type, "amount" to item.amount),
                        )
                        val meta = item.itemMeta
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "display=${meta?.displayName()}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "lore=${meta?.lore()}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "modelData=${PhysicalKeyUtil.customModelData(item)}"))
                        val pdc = meta?.persistentDataContainer
                        val keys = pdc?.keys.orEmpty().sortedBy { it.asString() }
                        if (pdc == null || keys.isEmpty()) {
                            CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "pdc=none"))
                        } else {
                            keys.forEach { key ->
                                CommandMessages.chat(
                                    player,
                                    MessageKeys.DEBUG_KEY_LINE,
                                    mapOf("line" to "pdc ${key.asString()} = ${ItemUtil.describeData(pdc, key)}"),
                                )
                            }
                        }
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("key")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_ITEM))
                    .executes { context ->
                        val player = context.source.sender as? Player
                        if (player == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla debug key"))
                            return@executes 0
                        }
                        val item = player.inventory.itemInMainHand
                        if (item.type == Material.AIR) {
                            CommandMessages.chat(player, MessageKeys.DEBUG_KEY_EMPTY)
                            return@executes 0
                        }

                        val keyService = SlateAPI.keyService()
                        val crateManager = SlateAPI.crateManager()
                        if (keyService == null || crateManager == null) {
                            CommandMessages.notInitialized(player)
                            return@executes 0
                        }

                        val isSlateKey = PhysicalKeyUtil.isSlateKey(item)
                        val stampedCrateId = PhysicalKeyUtil.crateId(item)
                        val stampedProvider = PhysicalKeyUtil.providerType(item)
                        val stampedProviderItemId = PhysicalKeyUtil.providerItemId(item)
                        val stampedCustomItemId = ItemUtil.getData(item, SlateKeys.KEY_CUSTOM_ITEM_ID, PersistentDataType.STRING)
                        val crazyCratesTag = PhysicalKeyUtil.crazyCratesCrateId(item)
                        val recognizedCrate = keyService.getCrateForKey(item)

                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_HEADER)
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "item=${item.type} amount=${item.amount}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "slate.isKey=$isSlateKey"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "pdc.crateId=${stampedCrateId ?: "null"}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "pdc.provider=${stampedProvider?.name ?: "null"}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "pdc.providerItemId=${stampedProviderItemId ?: "null"}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "pdc.customItemId=${stampedCustomItemId ?: "null"}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "modelData=${PhysicalKeyUtil.customModelData(item)}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "crazycrates.crateKey=${crazyCratesTag ?: "null"}"))
                        CommandMessages.chat(player, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "recognizedCrate=${recognizedCrate?.id ?: "null"}"))

                        if (recognizedCrate == null) {
                            val expected = PhysicalKeyUtil.keyCrateId(item) ?: "unknown"
                            CommandMessages.chat(player, MessageKeys.DEBUG_KEY_MISMATCH, mapOf("crate" to expected))
                        } else {
                            CommandMessages.chat(player, MessageKeys.DEBUG_KEY_MATCH, mapOf("crate" to recognizedCrate.id))
                        }
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("crate")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_CRATE))
                    .executes { context ->
                        debugCrates(context.source, crateId = null)
                    }
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .executes { context ->
                                debugCrates(context.source, StringArgumentType.getString(context, "crate"))
                            },
                    ),
            )
            .then(
                Commands.literal("player")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_PLAYER))
                    .executes { context ->
                        val player = context.source.sender as? Player
                        if (player == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla debug player"))
                            return@executes 0
                        }
                        debugPlayer(player)
                    },
            )
            .then(
                Commands.literal("eligibility")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_ELIGIBILITY))
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .executes { context ->
                                debugEligibility(context.source, StringArgumentType.getString(context, "crate"))
                            },
                    ),
            )
            .then(
                Commands.literal("placeholder")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_PLACEHOLDER))
                    .then(
                        Commands.argument("crate", StringArgumentType.word())
                            .suggests { _, builder -> CommandHelpers.suggest(builder, CommandCandidates.crateIds()) }
                            .executes { context ->
                                val crateId = StringArgumentType.getString(context, "crate")
                                val vars = ProbabilityVariableService.crateVariables(crateId)
                                CommandMessages.chat(context.source.sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "crate placeholders for '$crateId'"))
                                vars.toSortedMap().forEach { (k, v) ->
                                    CommandMessages.chat(context.source.sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "<$k>=$v"))
                                }
                                Command.SINGLE_SUCCESS
                            }
                            .then(
                                Commands.argument("reward", StringArgumentType.word())
                                    .executes { context ->
                                        val crateId = StringArgumentType.getString(context, "crate")
                                        val rewardId = StringArgumentType.getString(context, "reward")
                                        val vars = ProbabilityVariableService.rewardVariables(crateId, rewardId)
                                        CommandMessages.chat(context.source.sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "reward placeholders for '$crateId/$rewardId'"))
                                        vars.toSortedMap().forEach { (k, v) ->
                                            CommandMessages.chat(context.source.sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "<$k>=$v"))
                                        }
                                        Command.SINGLE_SUCCESS
                                    },
                            ),
                    ),
            )
            .then(
                Commands.literal("database")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_DATABASE))
                    .executes { context ->
                        val cfg = SlateAPI.configManager()?.startup
                        if (cfg == null) {
                            CommandMessages.notInitialized(context.source.sender)
                            return@executes 0
                        }
                        CommandMessages.chat(
                            context.source.sender,
                            MessageKeys.DEBUG_DATABASE_SUMMARY,
                            mapOf(
                                "type" to cfg.database.type,
                                "pool" to cfg.database.poolSize,
                                "timeoutMs" to cfg.database.connectionTimeout.inWholeMilliseconds,
                            ),
                        )
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("storage")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_DATABASE))
                    .executes { context -> debugStorage(context.source.sender) },
            )
            .then(
                Commands.literal("scheduler")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_SCHEDULER))
                    .executes { context ->
                        val plugin = SlateAPI.plugin()
                        if (plugin == null) {
                            CommandMessages.notInitialized(context.source.sender)
                            return@executes 0
                        }
                        CommandMessages.chat(
                            context.source.sender,
                            MessageKeys.DEBUG_SCHEDULER_SUMMARY,
                            mapOf(
                                "platform" to ServerPlatform.of(plugin.scheduler.mode()),
                                "dispatcher" to plugin.globalDispatcher::class.simpleName,
                            ),
                        )
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("integrations")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS))
                    .executes { context ->
                        val sender = context.source.sender
                        val plugin = SlateAPI.plugin()
                        if (plugin == null) {
                            CommandMessages.notInitialized(sender)
                            return@executes 0
                        }
                        val probeStates = resolverProbeStates()
                        val economy = if (SlateAPI.economy() != null) "ready" else "none"
                        val states = "probes[$probeStates] economy[vault=$economy]"
                        CommandMessages.chat(sender, MessageKeys.DEBUG_INTEGRATIONS_SUMMARY, mapOf("states" to states))
                        plugin.integrations.lines().forEach { line ->
                            CommandMessages.chat(sender, MessageKeys.DEBUG_INTEGRATIONS_LINE, mapOf("line" to line))
                        }
                        Command.SINGLE_SUCCESS
                    },
            )
            .then(
                Commands.literal("metrics")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_INTEGRATIONS))
                    .executes { context -> debugMetrics(context.source.sender) },
            )
            .then(
                Commands.literal("dump")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_DUMP))
                    .executes { context -> debugDump(context.source.sender) },
            )
            .then(
                Commands.literal("toggle")
                    .requires(CommandHelpers.permission(SlatePermissions.ADMIN_DEBUG_TOGGLE))
                    .executes { context ->
                        val configManager = SlateAPI.configManager()
                        if (configManager == null) {
                            CommandMessages.notInitialized(context.source.sender)
                            return@executes 0
                        }
                        val on = configManager.debug.toggle()
                        CommandMessages.chat(context.source.sender, MessageKeys.DEBUG_KEY_LINE, mapOf("line" to "Debug is now $on"))
                        Command.SINGLE_SUCCESS
                    },
            )
            .build()

    /**
     * Builds the [SupportFile] report on the calling thread, which owns [sender], and writes the file off the server
     * threads. The reply with the file's path, or the failure, goes to [sender] on its own thread.
     */
    private fun debugDump(sender: CommandSender): Int {
        val plugin = SlateAPI.plugin()
        if (plugin == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        val scheduler = plugin.scheduler
        val recursiveCrates = SlateAPI.configManager()?.current?.crateScanRecursive ?: false
        val sources = SupportSources(
            storage = { plugin.storageService.diagnostics() },
            integrations = { plugin.integrations.lines() },
            metrics = { plugin.metrics?.diagnostics() },
            crateCount = { checkNotNull(SlateAPI.crateManager()) { "crates are not loaded" }.all().size },
            restartPending = { checkNotNull(SlateAPI.configManager()) { "config.yml is not loaded" }.restartPending() },
        )
        val report = SupportFile.report(plugin, scheduler.mode(), sources)
        CommandMessages.chat(sender, MessageKeys.DEBUG_DUMP_WRITING)
        SupportFile.write(plugin, scheduler, report, plugin.recentLog, recursiveCrates).whenComplete { file, failure ->
            if (failure != null) {
                LogUtil.warn(DUMP_SOURCE, "Cannot write the support file of /slate debug dump", unwrap(failure))
                CommandMessages.dispatchForSender(sender) { CommandMessages.chat(sender, MessageKeys.DEBUG_DUMP_FAILED) }
                return@whenComplete
            }
            val shown = plugin.dataFolder.toPath().resolve(DiagnosticFile.FOLDER).resolve(file.fileName).toString()
            CommandMessages.dispatchForSender(sender) {
                CommandMessages.chat(sender, MessageKeys.DEBUG_DUMP_WRITTEN, mapOf("path" to shown))
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun unwrap(failure: Throwable): Throwable =
        if (failure is CompletionException && failure.cause != null) failure.cause!! else failure

    /** Sends the lines of [so.alaz.slate.storage.TaffyStorage.diagnostics], which neither wait nor take a connection. */
    private fun debugStorage(sender: CommandSender): Int {
        val plugin = SlateAPI.plugin()
        if (plugin == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        CommandMessages.chat(sender, MessageKeys.DEBUG_STORAGE_HEADER)
        plugin.storageService.diagnostics().forEach { line ->
            CommandMessages.chat(
                sender,
                MessageKeys.DEBUG_STORAGE_LINE,
                mapOf("label" to line.label(), "value" to line.value()),
            )
        }
        return Command.SINGLE_SUCCESS
    }

    /** Sends the lines of [so.alaz.slate.metrics.StartedMetrics.diagnostics], which read cached state only. */
    private fun debugMetrics(sender: CommandSender): Int {
        val metrics = SlateAPI.plugin()?.metrics
        if (metrics == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        CommandMessages.chat(sender, MessageKeys.DEBUG_METRICS_HEADER)
        metrics.diagnostics().forEach { line ->
            CommandMessages.chat(
                sender,
                MessageKeys.DEBUG_METRICS_LINE,
                mapOf("label" to line.label(), "value" to line.value()),
            )
        }
        return Command.SINGLE_SUCCESS
    }

    private fun debugCrates(source: CommandSourceStack, crateId: String?): Int {
        val crateManager = SlateAPI.crateManager()
        if (crateManager == null) {
            CommandMessages.notInitialized(source.sender)
            return 0
        }
        if (crateId == null) {
            val crates = crateManager.all().sortedBy { it.id }
            CommandMessages.chat(source.sender, MessageKeys.DEBUG_CRATES_HEADER, mapOf("count" to crates.size))
            crates.take(20).forEach { crate ->
                CommandMessages.chat(
                    source.sender,
                    MessageKeys.DEBUG_CRATES_LINE,
                    mapOf(
                        "crate" to crate.id,
                        "prizes" to crate.prizes.size,
                        "tiers" to crate.tiers.size,
                        "mode" to "${crate.selection.mode}/${crate.selection.structure}",
                    ),
                )
            }
            return Command.SINGLE_SUCCESS
        }

        val crate = crateManager.byId(crateId)
        if (crate == null) {
            CommandMessages.chat(source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_HEADER,
            mapOf("crate" to crate.id, "name" to OwnerText(crate.name)),
        )
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_CORE,
            mapOf(
                "requiredKeys" to crate.requiredKeys,
                "maxPulls" to crate.maxPulls,
                "cooldown" to crate.cooldown,
                "worlds" to crate.allowedWorlds.ifEmpty { setOf("any") }.joinToString(","),
            ),
        )
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_SELECTION,
            mapOf(
                "selection" to "${crate.selection.mode}/${crate.selection.structure}",
                "allowEmpty" to crate.selection.allowEmpty,
                "emptyWeight" to crate.selection.emptyWeight,
            ),
        )
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_KEY,
            mapOf(
                "provider" to crate.keyDefinition.provider,
                "material" to crate.keyDefinition.material,
                "modelData" to crate.keyDefinition.customModelData,
            ),
        )
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_TIERS,
            mapOf("tiers" to crate.tiers.keys.sorted().joinToString(",").ifBlank { "none" }),
        )
        CommandMessages.chat(
            source.sender,
            MessageKeys.DEBUG_CRATE_PRIZES,
            mapOf("prizes" to crate.prizes.map { it.id }.sorted().joinToString(",").ifBlank { "none" }),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun debugPlayer(player: Player): Int {
        val location = player.location
        val maxHealth = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: player.health
        CommandMessages.chat(player, MessageKeys.DEBUG_PLAYER_HEADER, mapOf("player" to player.name, "uuid" to player.uniqueId))
        CommandMessages.chat(
            player,
            MessageKeys.DEBUG_PLAYER_LOCATION,
            mapOf("world" to player.world.key.asString(), "x" to location.blockX, "y" to location.blockY, "z" to location.blockZ),
        )
        CommandMessages.chat(
            player,
            MessageKeys.DEBUG_PLAYER_STATS,
            mapOf("gameMode" to player.gameMode, "op" to player.isOp, "health" to player.health, "maxHealth" to maxHealth),
        )
        CommandMessages.chat(
            player,
            MessageKeys.DEBUG_PLAYER_PERMISSIONS,
            mapOf(
                "open" to player.hasPermission(SlatePermissions.PLAYER_OPEN),
                "claim" to player.hasPermission(SlatePermissions.PLAYER_CLAIM),
                "keys" to player.hasPermission(SlatePermissions.PLAYER_KEYS),
            ),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun debugEligibility(source: CommandSourceStack, crateId: String): Int {
        val player = source.sender as? Player
        if (player == null) {
            CommandMessages.chat(source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla debug eligibility"))
            return 0
        }
        val crateManager = SlateAPI.crateManager()
        val keyService = SlateAPI.keyService()
        val storage = SlateAPI.storageService()
        val scope = SlateAPI.pluginScope()
        if (crateManager == null || keyService == null || storage == null || scope == null) {
            CommandMessages.notInitialized(player)
            return 0
        }
        val crate = crateManager.byId(crateId)
        if (crate == null) {
            CommandMessages.chat(player, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }

        CommandMessages.chat(player, MessageKeys.DEBUG_ELIGIBILITY_CHECKING, mapOf("crate" to crate.id))
        val worldAllowed = WorldRestrictionUtil.isAllowed(player.world, crate.allowedWorlds)
        val permitted = SlatePermissions.mayOpenCrate(player, crate.id)
        scope.launch {
            val cooldown = storage.getCooldown(player.uniqueId, crate.id)
            val opens = storage.countOpens(player.uniqueId, crate.id)
            val pity = storage.getPityCount(player.uniqueId, crate.id)
            val virtualKeys = keyService.getVirtualKeys(player.uniqueId, crate.id)
            val hasVirtual = keyService.hasKey(player, crate, so.alaz.slate.key.KeyType.Virtual)
            val hasPhysical = try {
                keyService.hasKey(player, crate, so.alaz.slate.key.KeyType.Physical)
            } catch (_: EntityUnavailableException) {
                return@launch
            }
            CommandMessages.dispatchForSender(player) {
                CommandMessages.chat(player, MessageKeys.DEBUG_ELIGIBILITY_HEADER, mapOf("crate" to crate.id))
                CommandMessages.chat(
                    player,
                    MessageKeys.DEBUG_ELIGIBILITY_PERMISSION,
                    mapOf(
                        "permission" to permitted,
                        "worldAllowed" to worldAllowed,
                    ),
                )
                CommandMessages.chat(
                    player,
                    MessageKeys.DEBUG_ELIGIBILITY_KEYS,
                    mapOf("virtualKeys" to virtualKeys, "hasVirtual" to hasVirtual, "hasPhysical" to hasPhysical),
                )
                CommandMessages.chat(
                    player,
                    MessageKeys.DEBUG_ELIGIBILITY_OPENS,
                    mapOf("opens" to opens, "maxPulls" to crate.maxPulls, "pity" to pity, "cooldown" to (cooldown ?: "none")),
                )
            }
        }
        return Command.SINGLE_SUCCESS
    }

    private fun resolverProbeStates(): String {
        val crateManager = SlateAPI.crateManager() ?: return "crate-manager=unavailable"
        val crates = crateManager.all()
        val keyTargets = crates.mapNotNull { crate -> runCatching { crate.keyDefinition.customItem() }.getOrNull() }
        val keyResolvable = keyTargets.count { customItem ->
            ItemFactory.canResolve(ItemBuildRequest(customItem = customItem, amount = 1))
        }

        val rewardTargets = crates
            .flatMap { it.prizes }
            .flatMap { it.items }
            .filter { !it.serialized.isNullOrBlank() || it.customItem != null }
        val rewardResolvable = rewardTargets.count { reward -> ItemFactory.canResolve(reward.toItemBuildRequest()) }

        return "keys=$keyResolvable/${keyTargets.size}, rewards=$rewardResolvable/${rewardTargets.size}"
    }
}
