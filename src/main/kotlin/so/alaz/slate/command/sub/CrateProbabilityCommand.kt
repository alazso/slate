package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.DoubleArgumentType
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.context.CommandContext
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateFileUpgrades
import so.alaz.slate.gui.editor.CrateEditorGui
import so.alaz.slate.gui.editor.CrateListGui
import so.alaz.slate.gui.editor.EditorCrateAccess
import so.alaz.slate.item.ItemStackCodec
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.OwnerText
import so.alaz.slate.probability.ChanceFormatter
import so.alaz.slate.probability.ProbabilityEngine
import so.alaz.taffy.platform.Durations

object CrateProbabilityCommand {
    private const val MAX_SIMULATION_ROLLS = 250_000
    private val deleteFlags = listOf("--confirm")
    private val editablePaths = listOf(
        "name",
        "state",
        "requiredKeys",
        "maxPulls",
        "cooldown",
        "allowedWorlds",
        "selection.mode",
        "selection.structure",
        "selection.allow-empty",
        "selection.empty-weight",
        "key.provider",
        "key.providerItemId",
        "key.material",
        "key.name",
    )

    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("crate")
            .requires {
                it.sender.hasPermission(SlatePermissions.ADMIN_CRATE) ||
                    it.sender.hasPermission(SlatePermissions.ADMIN_PROBABILITY) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_LIST) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_INFO) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_CREATE) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_CLONE) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_RENAME) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_DELETE) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_GET) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_SET) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_UNSET) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_ADD_REWARD) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_EDITOR) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_CHANCES) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_VALIDATE) ||
                    it.sender.hasPermission(SlatePermissions.CRATE_SIMULATE)
            }
            .then(listNode())
            .then(infoNode())
            .then(createNode())
            .then(cloneNode())
            .then(renameNode())
            .then(deleteNode("delete"))
            .then(deleteNode("remove"))
            .then(getNode())
            .then(setNode())
            .then(unsetNode())
            .then(addRewardNode())
            .then(editorNode())
            .then(chancesNode())
            .then(validateNode())
            .then(simulateNode())
            .build()

    private fun listNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("list")
            .requires { hasPermission(it, SlatePermissions.CRATE_LIST) }
            .executes { context ->
                val crates = SlateAPI.crateManager()?.all().orEmpty().sortedBy { it.id }
                if (crates.isEmpty()) {
                    CommandMessages.chat(context.source.sender, MessageKeys.LIST_EMPTY)
                    return@executes Command.SINGLE_SUCCESS
                }
                val list = crates.joinToString(", ") { it.id }
                CommandMessages.chat(context.source.sender, MessageKeys.LIST_LOADED, mapOf("count" to crates.size, "list" to list))
                Command.SINGLE_SUCCESS
            }
            .build()

    private fun infoNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("info")
            .requires { hasPermission(it, SlatePermissions.CRATE_INFO) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .executes { context ->
                        val crateId = StringArgumentType.getString(context, "crate")
                        val crate = ProbabilityCommandSupport.requireCrate(crateId)
                        if (crate == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                            return@executes 0
                        }
                        CommandMessages.raw(
                            context.source.sender,
                            "<green>{crate}</green> <gray>name={name} mode={mode}/{structure} rewards={rewards} tiers={tiers}</gray>",
                            mapOf("crate" to crate.id, "name" to OwnerText(crate.name), "mode" to crate.selection.mode, "structure" to crate.selection.structure, "rewards" to crate.prizes.size, "tiers" to crate.tiers.size),
                        )
                        Command.SINGLE_SUCCESS
                    },
            )
            .build()

    private fun createNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("create")
            .requires { hasPermission(it, SlatePermissions.CRATE_CREATE) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .executes { context ->
                        val crateId = StringArgumentType.getString(context, "crate")
                        if (refuseDisallowedId(context.source.sender, crateId)) return@executes 0
                        val existing = ProbabilityCommandSupport.findCrateFile(crateId)
                        if (existing != null) {
                            CommandMessages.raw(context.source.sender, "<red>Crate '{crate}' already exists.</red>", mapOf("crate" to crateId))
                            return@executes 0
                        }
                        val cratesDir = cratesDir() ?: return@executes 0
                        val file = File(cratesDir, "${crateId}.yml")
                        val yaml = YamlConfiguration().apply {
                            set(CrateFileUpgrades.VERSION_KEY, CrateFileUpgrades.CURRENT_VERSION)
                            set("name", crateId)
                            set("selection.mode", "weighted")
                            set("selection.structure", "flat")
                            set("requiredKeys", 1)
                            set("key.material", "TRIPWIRE_HOOK")
                            set("prizes.default.name", "Default Reward")
                            set("prizes.default.weight", 1)
                            set("prizes.default.messages", listOf("<green>You won ${crateId}.</green>"))
                        }
                        val result = ProbabilityCommandSupport.saveAndReload(file, yaml)
                        if (!result.success) {
                            CommandMessages.raw(context.source.sender, "<red>{error}</red>", mapOf("error" to (result.message ?: "Failed to create crate.")))
                            return@executes 0
                        }
                        CommandMessages.chat(context.source.sender, MessageKeys.CRATE_CREATED, mapOf("crate" to crateId))
                        Command.SINGLE_SUCCESS
                    },
            )
            .build()

    private fun cloneNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("clone")
            .requires { hasPermission(it, SlatePermissions.CRATE_CLONE) }
            .then(
                Commands.argument("source", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(
                        Commands.argument("target", StringArgumentType.word())
                            .executes { context ->
                                val sourceId = StringArgumentType.getString(context, "source")
                                val targetId = StringArgumentType.getString(context, "target")
                                if (refuseDisallowedId(context.source.sender, targetId)) return@executes 0
                                val sourceFile = ProbabilityCommandSupport.findCrateFile(sourceId)
                                if (sourceFile == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to sourceId))
                                    return@executes 0
                                }
                                if (ProbabilityCommandSupport.findCrateFile(targetId) != null) {
                                    CommandMessages.raw(context.source.sender, "<red>Crate '{target}' already exists.</red>", mapOf("target" to targetId))
                                    return@executes 0
                                }
                                val targetFile = File(sourceFile.parentFile, "${targetId}.yml")
                                Files.copy(sourceFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                val summary = SlateAPI.crateManager()?.reload()
                                if (summary?.fileOutcomes?.get(targetFile.path)?.status != so.alaz.slate.crate.ReloadFileStatus.UPDATED) {
                                    CommandMessages.raw(context.source.sender, "<red>Cloned file but reload failed for '{target}'.</red>", mapOf("target" to targetId))
                                    return@executes 0
                                }
                                CommandMessages.chat(
                                    context.source.sender,
                                    MessageKeys.CRATE_CLONED,
                                    mapOf("source" to sourceId, "target" to targetId),
                                )
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    private fun renameNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("rename")
            .requires { hasPermission(it, SlatePermissions.CRATE_RENAME) }
            .then(
                Commands.argument("old", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(
                        Commands.argument("new", StringArgumentType.word())
                            .executes { context ->
                                val oldId = StringArgumentType.getString(context, "old")
                                val newId = StringArgumentType.getString(context, "new")
                                if (refuseDisallowedId(context.source.sender, newId)) return@executes 0
                                val file = ProbabilityCommandSupport.findCrateFile(oldId)
                                if (file == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to oldId))
                                    return@executes 0
                                }
                                if (ProbabilityCommandSupport.findCrateFile(newId) != null) {
                                    CommandMessages.raw(context.source.sender, "<red>Crate '{target}' already exists.</red>", mapOf("target" to newId))
                                    return@executes 0
                                }
                                val target = File(file.parentFile, "${newId}.yml")
                                Files.move(file.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                val summary = SlateAPI.crateManager()?.reload()
                                val updated = summary?.fileOutcomes?.get(target.path)?.status == so.alaz.slate.crate.ReloadFileStatus.UPDATED
                                if (!updated) {
                                    CommandMessages.raw(context.source.sender, "<red>Renamed file but reload failed for '{target}'.</red>", mapOf("target" to newId))
                                    return@executes 0
                                }
                                CommandMessages.chat(
                                    context.source.sender,
                                    MessageKeys.CRATE_RENAMED,
                                    mapOf("old" to oldId, "new" to newId),
                                )
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    private fun deleteNode(literal: String): LiteralCommandNode<CommandSourceStack> =
        Commands.literal(literal)
            .requires { hasPermission(it, SlatePermissions.CRATE_DELETE) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .executes { context ->
                        CommandMessages.chat(context.source.sender, MessageKeys.CRATE_CONFIRM_REQUIRED)
                        0
                    }
                    .then(
                        Commands.argument("flags", StringArgumentType.greedyString())
                            .suggests { _, builder -> suggestFlags(builder, deleteFlags) }
                            .executes { context ->
                                val flags = CommandFlagUtil.tokenize(StringArgumentType.getString(context, "flags"))
                                if (!CommandFlagUtil.hasFlag(flags, "--confirm")) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.CRATE_CONFIRM_REQUIRED)
                                    return@executes 0
                                }
                                val crateId = StringArgumentType.getString(context, "crate")
                                val file = ProbabilityCommandSupport.findCrateFile(crateId)
                                if (file == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                if (!file.delete()) {
                                    CommandMessages.raw(context.source.sender, "<red>Failed to delete crate file for '{crate}'.</red>", mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                SlateAPI.crateManager()?.reload()
                                CommandMessages.chat(context.source.sender, MessageKeys.CRATE_DELETED, mapOf("crate" to crateId))
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    private fun getNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("get")
            .requires { hasPermission(it, SlatePermissions.CRATE_GET) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(
                        Commands.argument("path", StringArgumentType.word())
                            .suggests { context, builder -> suggestPaths(builder) }
                            .executes { context ->
                                val crateId = StringArgumentType.getString(context, "crate")
                                val path = StringArgumentType.getString(context, "path")
                                val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
                                if (loaded == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                val value = loaded.second.get(path)
                                CommandMessages.chat(
                                    context.source.sender,
                                    MessageKeys.CRATE_PATH_VALUE,
                                    mapOf("path" to path, "value" to renderYamlValue(value)),
                                )
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    private fun setNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("set")
            .requires { hasPermission(it, SlatePermissions.CRATE_SET) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(
                        Commands.argument("path", StringArgumentType.word())
                            .suggests { context, builder -> suggestPaths(builder) }
                            .then(
                                Commands.argument("value", StringArgumentType.greedyString())
                                    .executes { context ->
                                        val crateId = StringArgumentType.getString(context, "crate")
                                        val path = StringArgumentType.getString(context, "path")
                                        val rawValue = StringArgumentType.getString(context, "value")
                                        val crate = ProbabilityCommandSupport.requireCrate(crateId)
                                        if (crate == null) {
                                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                                            return@executes 0
                                        }
                                        val mutability = ProbabilityCommandSupport.mutability(crate)
                                        if (!mutability.allowed) {
                                            CommandMessages.raw(context.source.sender, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")))
                                            return@executes 0
                                        }
                                        val value = if (path == "cooldown") {
                                            val cooldown = Durations.parseOrNull(rawValue)
                                            if (cooldown == null) {
                                                CommandMessages.raw(context.source.sender, "<red>Invalid duration: expected ${Durations.EXPECTED}.</red>")
                                                return@executes 0
                                            }
                                            Durations.format(cooldown)
                                        } else {
                                            parseYamlValue(rawValue)
                                        }
                                        val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
                                        if (loaded == null) {
                                            CommandMessages.raw(context.source.sender, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crateId))
                                            return@executes 0
                                        }
                                        val (file, yaml) = loaded
                                        yaml.set(path, value)
                                        val reloadResult = ProbabilityCommandSupport.saveAndReload(file, yaml)
                                        if (!reloadResult.success) {
                                            CommandMessages.raw(context.source.sender, "<red>{error}</red>", mapOf("error" to (reloadResult.message ?: "Reload failed.")))
                                            return@executes 0
                                        }
                                        CommandMessages.chat(
                                            context.source.sender,
                                            MessageKeys.CRATE_PATH_SET,
                                            mapOf("path" to path, "crate" to crateId),
                                        )
                                        Command.SINGLE_SUCCESS
                                    },
                            ),
                    ),
            )
            .build()

    private fun unsetNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("unset")
            .requires { hasPermission(it, SlatePermissions.CRATE_UNSET) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(
                        Commands.argument("path", StringArgumentType.word())
                            .suggests { context, builder -> suggestPaths(builder) }
                            .executes { context ->
                                val crateId = StringArgumentType.getString(context, "crate")
                                val path = StringArgumentType.getString(context, "path")
                                val crate = ProbabilityCommandSupport.requireCrate(crateId)
                                if (crate == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                val mutability = ProbabilityCommandSupport.mutability(crate)
                                if (!mutability.allowed) {
                                    CommandMessages.raw(context.source.sender, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")))
                                    return@executes 0
                                }
                                val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
                                if (loaded == null) {
                                    CommandMessages.raw(context.source.sender, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                val (file, yaml) = loaded
                                yaml.set(path, null)
                                val reloadResult = ProbabilityCommandSupport.saveAndReload(file, yaml)
                                if (!reloadResult.success) {
                                    CommandMessages.raw(context.source.sender, "<red>{error}</red>", mapOf("error" to (reloadResult.message ?: "Reload failed.")))
                                    return@executes 0
                                }
                                CommandMessages.chat(
                                    context.source.sender,
                                    MessageKeys.CRATE_PATH_UNSET,
                                    mapOf("path" to path, "crate" to crateId),
                                )
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    private fun addRewardNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("addreward")
            .requires { hasPermission(it, SlatePermissions.CRATE_ADD_REWARD) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .then(addRewardHandNode())
                    .then(addRewardInventoryNode())
                    .then(addRewardItemNode()),
            )
            .build()

    private fun editorNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("editor")
            .requires { hasPermission(it, SlatePermissions.CRATE_EDITOR) }
            .executes { context ->
                openEditor(context, null)
            }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder -> CommandSuggestions.suggestCrateIds(context.source, builder) }
                    .executes { context ->
                        openEditor(context, StringArgumentType.getString(context, "crate"))
                    },
            )
            .build()

    private fun openEditor(context: CommandContext<CommandSourceStack>, crateId: String?): Int {
        val sender = context.source.sender
        val player = sender as? Player
        if (player == null) {
            CommandMessages.chat(sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla crate editor"))
            return 0
        }

        val guiService = SlateAPI.guiService()
        val scope = SlateAPI.pluginScope()
        if (guiService == null || scope == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }

        val target = if (crateId.isNullOrBlank()) {
            CrateListGui()
        } else {
            val crate = EditorCrateAccess.findCrate(crateId)
            if (crate == null) {
                CommandMessages.chat(sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                return 0
            }
            CrateEditorGui(crate)
        }
        scope.launch {
            guiService.openGui(player, target)
        }
        return Command.SINGLE_SUCCESS
    }

    private fun addRewardHandNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("hand")
            .then(
                Commands.argument("reward", StringArgumentType.word())
                    .executes { context -> addRewardFromHand(context, null, null) }
                    .then(
                        Commands.literal("tier")
                            .then(
                                Commands.argument("tierValue", StringArgumentType.word())
                                    .suggests { context, builder -> suggestTierIds(context, builder) }
                                    .executes { context ->
                                        addRewardFromHand(
                                            context,
                                            StringArgumentType.getString(context, "tierValue"),
                                            null,
                                        )
                                    }
                                    .then(
                                        Commands.literal("value")
                                            .then(
                                                Commands.argument("number", DoubleArgumentType.doubleArg(0.000001))
                                                    .executes { context ->
                                                        addRewardFromHand(
                                                            context,
                                                            StringArgumentType.getString(context, "tierValue"),
                                                            DoubleArgumentType.getDouble(context, "number"),
                                                        )
                                                    },
                                            ),
                                    ),
                            ),
                    )
                    .then(
                        Commands.literal("value")
                            .then(
                                Commands.argument("number", DoubleArgumentType.doubleArg(0.000001))
                                    .executes { context ->
                                        addRewardFromHand(context, null, DoubleArgumentType.getDouble(context, "number"))
                                    },
                            ),
                    ),
            )
            .build()

    private fun addRewardInventoryNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("inventory")
            .then(
                Commands.argument("prefix", StringArgumentType.word())
                    .executes { context -> addRewardsFromInventory(context, null, null) }
                    .then(
                        Commands.literal("tier")
                            .then(
                                Commands.argument("tierValue", StringArgumentType.word())
                                    .suggests { context, builder -> suggestTierIds(context, builder) }
                                    .executes { context ->
                                        addRewardsFromInventory(
                                            context,
                                            StringArgumentType.getString(context, "tierValue"),
                                            null,
                                        )
                                    }
                                    .then(
                                        Commands.literal("value")
                                            .then(
                                                Commands.argument("number", DoubleArgumentType.doubleArg(0.000001))
                                                    .executes { context ->
                                                        addRewardsFromInventory(
                                                            context,
                                                            StringArgumentType.getString(context, "tierValue"),
                                                            DoubleArgumentType.getDouble(context, "number"),
                                                        )
                                                    },
                                            ),
                                    ),
                            ),
                    )
                    .then(
                        Commands.literal("value")
                            .then(
                                Commands.argument("number", DoubleArgumentType.doubleArg(0.000001))
                                    .executes { context ->
                                        addRewardsFromInventory(context, null, DoubleArgumentType.getDouble(context, "number"))
                                    },
                            ),
                    ),
            )
            .build()

    private fun addRewardItemNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("item")
            .then(
                Commands.argument("reward", StringArgumentType.word())
                    .then(
                        Commands.argument("item", StringArgumentType.greedyString())
                            .executes { context ->
                                val itemText = StringArgumentType.getString(context, "item")
                                addRewardFromItemString(context, itemText, null, null)
                            },
                    ),
            )
            .build()

    private fun addRewardFromHand(
        context: CommandContext<CommandSourceStack>,
        tier: String?,
        value: Double?,
    ): Int {
        val player = context.source.sender as? Player
        if (player == null) {
            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla crate addreward hand"))
            return 0
        }
        val held = player.inventory.itemInMainHand
        if (held.type.isAir) {
            CommandMessages.raw(player, "<red>Hold an item in your main hand.</red>")
            return 0
        }
        val rewardId = StringArgumentType.getString(context, "reward")
        return addSerializedReward(
            source = context.source,
            crateId = StringArgumentType.getString(context, "crate"),
            rewardId = rewardId,
            stack = held.clone(),
            tier = tier,
            value = value,
        )
    }

    private fun addRewardsFromInventory(
        context: CommandContext<CommandSourceStack>,
        tier: String?,
        value: Double?,
    ): Int {
        val player = context.source.sender as? Player
        if (player == null) {
            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_ONLY_PLAYERS, mapOf("command" to "/sla crate addreward inventory"))
            return 0
        }
        val prefix = StringArgumentType.getString(context, "prefix")
        val crateId = StringArgumentType.getString(context, "crate")
        val crate = ProbabilityCommandSupport.requireCrate(crateId)
        if (crate == null) {
            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }
        val mutability = ProbabilityCommandSupport.mutability(crate)
        if (!mutability.allowed) {
            CommandMessages.raw(context.source.sender, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")))
            return 0
        }
        validateRewardInputs(context.source, crate, tier, value)?.let { return it }
        val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
        if (loaded == null) {
            CommandMessages.raw(context.source.sender, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crateId))
            return 0
        }
        val (file, yaml) = loaded
        val items = player.inventory.contents.filterNotNull().filter { !it.type.isAir }
        if (items.isEmpty()) {
            CommandMessages.raw(context.source.sender, "<red>Your inventory is empty.</red>")
            return 0
        }
        val existing = yaml.getConfigurationSection("prizes")?.getKeys(false).orEmpty().toMutableSet()
        var added = 0
        items.forEachIndexed { index, stack ->
            val rewardId = uniqueRewardId(existing, "${prefix}_${index + 1}")
            val applied = applyRewardToYaml(
                yaml = yaml,
                crate = crate,
                rewardId = rewardId,
                stack = stack.clone(),
                tier = tier,
                value = value,
            )
            if (applied) {
                existing += rewardId
                added++
            }
        }
        if (added == 0) {
            return 0
        }
        val reloadResult = ProbabilityCommandSupport.saveAndReload(file, yaml)
        if (!reloadResult.success) {
            CommandMessages.raw(context.source.sender, "<red>{error}</red>", mapOf("error" to (reloadResult.message ?: "Reload failed.")))
            return 0
        }
        CommandMessages.chat(
            context.source.sender,
            MessageKeys.CRATE_ADDREWARD_BULK_ADDED,
            mapOf("count" to added, "crate" to crateId),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun addRewardFromItemString(
        context: CommandContext<CommandSourceStack>,
        itemText: String,
        tier: String?,
        value: Double?,
    ): Int {
        val stack = parseMinecraftItem(itemText)
        if (stack == null) {
            CommandMessages.raw(context.source.sender, "<red>Could not parse item string.</red>")
            return 0
        }
        return addSerializedReward(
            source = context.source,
            crateId = StringArgumentType.getString(context, "crate"),
            rewardId = StringArgumentType.getString(context, "reward"),
            stack = stack,
            tier = tier,
            value = value,
        )
    }

    private fun addSerializedReward(
        source: CommandSourceStack,
        crateId: String,
        rewardId: String,
        stack: ItemStack,
        tier: String?,
        value: Double?,
    ): Int {
        val crate = ProbabilityCommandSupport.requireCrate(crateId)
        if (crate == null) {
            CommandMessages.chat(source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
            return 0
        }
        val mutability = ProbabilityCommandSupport.mutability(crate)
        if (!mutability.allowed) {
            CommandMessages.raw(source.sender, "<red>{warning}</red>", mapOf("warning" to (mutability.warning ?: "This crate cannot be edited.")))
            return 0
        }
        validateRewardInputs(source, crate, tier, value)?.let { return it }
        val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
        if (loaded == null) {
            CommandMessages.raw(source.sender, "<red>Crate file for '{crate}' is missing.</red>", mapOf("crate" to crateId))
            return 0
        }
        val (file, yaml) = loaded
        val existing = yaml.getConfigurationSection("prizes")?.getKeys(false).orEmpty()
        if (existing.contains(rewardId)) {
            CommandMessages.raw(source.sender, "<red>Reward '{reward}' already exists in '{crate}'.</red>", mapOf("reward" to rewardId, "crate" to crateId))
            return 0
        }
        val applied = applyRewardToYaml(
            yaml = yaml,
            crate = crate,
            rewardId = rewardId,
            stack = stack,
            tier = tier,
            value = value,
        )
        if (!applied) {
            return 0
        }
        val reloadResult = ProbabilityCommandSupport.saveAndReload(file, yaml)
        if (!reloadResult.success) {
            CommandMessages.raw(source.sender, "<red>{error}</red>", mapOf("error" to (reloadResult.message ?: "Reload failed.")))
            return 0
        }
        CommandMessages.chat(
            source.sender,
            MessageKeys.CRATE_ADDREWARD_ADDED,
            mapOf("reward" to rewardId, "crate" to crateId),
        )
        return Command.SINGLE_SUCCESS
    }

    private fun applyRewardToYaml(
        yaml: YamlConfiguration,
        crate: CrateDefinition,
        rewardId: String,
        stack: ItemStack,
        tier: String?,
        value: Double?,
    ): Boolean {
        if (crate.selection.structure == SelectionStructure.TIERS) {
            if (tier.isNullOrBlank()) {
                return false
            }
            if (!crate.tiers.containsKey(tier)) {
                return false
            }
            yaml.set("prizes.${rewardId}.tier", tier)
        }
        when (crate.selection.mode) {
            SelectionMode.WEIGHTED -> {
                val numeric = value?.toInt() ?: 1
                if (numeric <= 0) return false
                yaml.set("prizes.${rewardId}.weight", numeric)
                yaml.set("prizes.${rewardId}.chance", null)
            }

            SelectionMode.PERCENT -> {
                if (value == null) {
                    return false
                }
                yaml.set("prizes.${rewardId}.chance", value)
                yaml.set("prizes.${rewardId}.weight", null)
            }
        }
        val serialized = ItemStackCodec.serialize(stack)
        if (serialized == null) {
            return false
        }
        yaml.set("prizes.${rewardId}.name", rewardId)
        yaml.set("prizes.${rewardId}.items", listOf(mapOf("serialized" to serialized, "amount" to stack.amount)))
        return true
    }

    private fun validateRewardInputs(
        source: CommandSourceStack,
        crate: CrateDefinition,
        tier: String?,
        value: Double?,
    ): Int? {
        if (crate.selection.structure == SelectionStructure.TIERS && tier.isNullOrBlank()) {
            CommandMessages.raw(source.sender, "<red>Tier is required for tiered crates. Use: tier <tier-id>.</red>")
            return 0
        }
        if (!tier.isNullOrBlank() && crate.selection.structure == SelectionStructure.TIERS && !crate.tiers.containsKey(tier)) {
            CommandMessages.chat(source.sender, MessageKeys.COMMON_UNKNOWN_TIER, mapOf("tier" to tier))
            return 0
        }
        if (crate.selection.mode == SelectionMode.PERCENT && value == null) {
            CommandMessages.raw(source.sender, "<red>Percent-mode crates require: value <chance>.</red>")
            return 0
        }
        if (crate.selection.mode == SelectionMode.WEIGHTED && value != null && value.toInt() <= 0) {
            CommandMessages.raw(source.sender, "<red>Weight must be greater than 0.</red>")
            return 0
        }
        return null
    }

    private fun uniqueRewardId(existing: Set<String>, base: String): String {
        if (!existing.contains(base)) return base
        var idx = 2
        while (existing.contains("${base}_$idx")) {
            idx++
        }
        return "${base}_$idx"
    }

    private fun parseMinecraftItem(raw: String): ItemStack? {
        val factory = Bukkit.getItemFactory()
        val method = factory.javaClass.methods.firstOrNull {
            it.name == "createItemStack" &&
                it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: return null
        return runCatching { method.invoke(factory, raw) as? ItemStack }.getOrNull()
    }

    private fun chancesNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("chances")
            .requires { hasPermission(it, SlatePermissions.CRATE_CHANCES) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder ->
                        CommandSuggestions.suggestCrateIds(context.source, builder)
                    }
                    .executes { context ->
                        val crateId = StringArgumentType.getString(context, "crate")
                        val crate = ProbabilityCommandSupport.requireCrate(crateId)
                        if (crate == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                            return@executes 0
                        }
                        val table = ProbabilityEngine().buildTable(crate)
                        CommandMessages.chat(
                            context.source.sender,
                            MessageKeys.CRATE_CHANCES_HEADER,
                            mapOf("crate" to crate.id, "mode" to table.mode, "structure" to table.structure, "total" to table.totalConfiguredValue),
                        )
                        if (table.emptyChance > 0.0) {
                            CommandMessages.chat(
                                context.source.sender,
                                MessageKeys.CRATE_CHANCES_EMPTY,
                                mapOf("empty" to ChanceFormatter.display(table.emptyChance, hidden = false)),
                            )
                        }
                        table.rows.sortedByDescending { it.effectiveChance }.forEach { row ->
                            val tierPart = if (table.structure == SelectionStructure.TIERS) {
                                " tier=${row.tierId} tierChance=${ChanceFormatter.percent(row.tierChance ?: 0.0)} local=${ChanceFormatter.percent(row.localChance)}"
                            } else {
                                ""
                            }
                            CommandMessages.chat(
                                context.source.sender,
                                MessageKeys.CRATE_CHANCES_LINE,
                                mapOf(
                                    "prize" to row.prize.id,
                                    "configured" to row.configuredValue,
                                    "tierPart" to tierPart,
                                    "effective" to ChanceFormatter.display(row.effectiveChance, hidden = false),
                                ),
                            )
                        }
                        Command.SINGLE_SUCCESS
                    },
            )
            .build()

    private fun validateNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("validate")
            .requires { hasPermission(it, SlatePermissions.CRATE_VALIDATE) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder ->
                        CommandSuggestions.suggestCrateIds(context.source, builder)
                    }
                    .executes { context ->
                        val crateId = StringArgumentType.getString(context, "crate")
                        val loaded = ProbabilityCommandSupport.loadCrateFile(crateId)
                        if (loaded == null) {
                            CommandMessages.chat(context.source.sender, MessageKeys.CRATE_VALIDATE_ERRORS, mapOf("crate" to crateId, "count" to 1))
                            return@executes 0
                        }
                        val (file, yaml) = loaded
                        val result = ConfigValidator().validate(file, yaml)
                        if (result.isValid) {
                            CommandMessages.chat(context.source.sender, MessageKeys.CRATE_VALIDATE_OK, mapOf("crate" to crateId))
                            return@executes Command.SINGLE_SUCCESS
                        }
                        CommandMessages.chat(context.source.sender, MessageKeys.CRATE_VALIDATE_ERRORS, mapOf("crate" to crateId, "count" to result.errors.size))
                        result.errors.take(10).forEach { err ->
                            CommandMessages.chat(context.source.sender, MessageKeys.CRATE_VALIDATE_ERROR_LINE, mapOf("path" to err.keyPath, "message" to err.message))
                        }
                        Command.SINGLE_SUCCESS
                    },
            )
            .build()

    private fun simulateNode(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("simulate")
            .requires { hasPermission(it, SlatePermissions.CRATE_SIMULATE) }
            .then(
                Commands.argument("crate", StringArgumentType.word())
                    .suggests { context, builder ->
                        CommandSuggestions.suggestCrateIds(context.source, builder)
                    }
                    .then(
                        Commands.argument("rolls", IntegerArgumentType.integer(1))
                            .executes { context ->
                                val crateId = StringArgumentType.getString(context, "crate")
                                val requestedRolls = IntegerArgumentType.getInteger(context, "rolls")
                                val crate = ProbabilityCommandSupport.requireCrate(crateId)
                                if (crate == null) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to crateId))
                                    return@executes 0
                                }
                                val rolls = requestedRolls.coerceAtMost(MAX_SIMULATION_ROLLS)
                                if (requestedRolls > MAX_SIMULATION_ROLLS) {
                                    CommandMessages.chat(context.source.sender, MessageKeys.CRATE_SIM_CAP, mapOf("max" to MAX_SIMULATION_ROLLS))
                                }
                                val scope = SlateAPI.pluginScope()
                                val plugin = SlateAPI.plugin()
                                if (scope == null || plugin == null) {
                                    CommandMessages.notInitialized(context.source.sender)
                                    return@executes 0
                                }
                                CommandMessages.chat(context.source.sender, MessageKeys.CRATE_SIM_START, mapOf("rolls" to rolls, "crate" to crate.id))
                                scope.launch {
                                    val engine = ProbabilityEngine()
                                    val counts = mutableMapOf<String, Int>()
                                    var empty = 0
                                    repeat(rolls) {
                                        val pick = engine.roll(crate).prize
                                        if (pick == null) {
                                            empty++
                                        } else {
                                            counts[pick.id] = (counts[pick.id] ?: 0) + 1
                                        }
                                    }
                                    val total = rolls.toDouble()
                                    val lines = counts.entries
                                        .sortedByDescending { it.value }
                                        .take(10)
                                        .map { (id, count) ->
                                            val chance = count.toDouble() / total
                                            "$id=$count (${ChanceFormatter.percent(chance)})"
                                        }
                                    withContext(plugin.globalDispatcher) {
                                        CommandMessages.chat(context.source.sender, MessageKeys.CRATE_SIM_DONE, mapOf("crate" to crate.id, "rolls" to rolls))
                                        lines.forEach { line ->
                                            CommandMessages.chat(context.source.sender, MessageKeys.CRATE_SIM_LINE, mapOf("line" to line))
                                        }
                                        if (empty > 0) {
                                            val chance = empty.toDouble() / total
                                            CommandMessages.chat(context.source.sender, MessageKeys.CRATE_SIM_LINE, mapOf("line" to "empty=$empty (${ChanceFormatter.percent(chance)})"))
                                        }
                                    }
                                }
                                Command.SINGLE_SUCCESS
                            },
                    ),
            )
            .build()

    /**
     * Sends [sender] the refusal of [crateId] when [ProbabilityCommandSupport.isAllowedCrateId] rejects it, and returns
     * whether it did.
     */
    private fun refuseDisallowedId(sender: CommandSender, crateId: String): Boolean {
        if (ProbabilityCommandSupport.isAllowedCrateId(crateId)) return false
        CommandMessages.raw(sender, ProbabilityCommandSupport.DISALLOWED_CRATE_ID_MESSAGE, mapOf("crate" to crateId))
        return true
    }

    private fun hasPermission(source: CommandSourceStack, permission: String): Boolean =
        source.sender.hasPermission(permission) ||
            source.sender.hasPermission(SlatePermissions.ADMIN_PROBABILITY) ||
            source.sender.hasPermission(SlatePermissions.ADMIN_CRATE)

    private fun suggestFlags(
        builder: com.mojang.brigadier.suggestion.SuggestionsBuilder,
        flags: List<String>,
    ): java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> {
        val token = builder.remaining.substringAfterLast(' ', builder.remaining).lowercase()
        flags.filter { token.isBlank() || it.startsWith(token) }.forEach(builder::suggest)
        return builder.buildFuture()
    }

    private fun suggestPaths(
        builder: com.mojang.brigadier.suggestion.SuggestionsBuilder,
    ): java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> {
        val token = builder.remaining.lowercase()
        editablePaths
            .asSequence()
            .filter { token.isBlank() || it.lowercase().startsWith(token) }
            .forEach(builder::suggest)
        return builder.buildFuture()
    }

    private fun suggestTierIds(
        context: CommandContext<CommandSourceStack>,
        builder: com.mojang.brigadier.suggestion.SuggestionsBuilder,
    ): java.util.concurrent.CompletableFuture<com.mojang.brigadier.suggestion.Suggestions> {
        val crateId = runCatching { StringArgumentType.getString(context, "crate") }.getOrNull()
        val crate = crateId?.let { ProbabilityCommandSupport.requireCrate(it) }
        val token = builder.remaining.lowercase()
        crate?.tiers?.keys
            ?.sorted()
            ?.asSequence()
            ?.filter { token.isBlank() || it.lowercase().startsWith(token) }
            ?.forEach(builder::suggest)
        return builder.buildFuture()
    }

    private fun parseYamlValue(raw: String): Any? {
        val trimmed = raw.trim()
        if (trimmed.equals("null", true) || trimmed == "~") return null
        val temp = YamlConfiguration()
        return runCatching {
            temp.loadFromString("value: $raw")
            temp.get("value")
        }.getOrElse { raw }
    }

    private fun renderYamlValue(value: Any?): String = when (value) {
        null -> "null"
        is List<*> -> value.joinToString(prefix = "[", postfix = "]")
        is Map<*, *> -> value.entries.joinToString(prefix = "{", postfix = "}") { "${it.key}=${it.value}" }
        else -> value.toString()
    }

    private fun cratesDir(): File? {
        val plugin = SlateAPI.plugin()
        if (plugin == null) return null
        return File(plugin.dataFolder, "crates").apply { mkdirs() }
    }
}
