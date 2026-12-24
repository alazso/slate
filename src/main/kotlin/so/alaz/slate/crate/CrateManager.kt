package so.alaz.slate.crate

import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.toKotlinDuration
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
import org.bukkit.plugin.java.JavaPlugin
import org.jetbrains.annotations.VisibleForTesting
import so.alaz.slate.economy.MoneyAmounts
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.config.SlotRangeParser
import so.alaz.slate.config.ValidationResult
import so.alaz.slate.config.ValidationWarning
import so.alaz.slate.display.CrateDisplayConfig
import so.alaz.slate.display.CrateItemDisplayConfig
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.probability.SelectionDefinition
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.config.ConfigLoadException
import so.alaz.taffy.config.ConfigProblem
import so.alaz.taffy.config.YamlFolder
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.platform.Durations

private const val CRATE_FILE_SUFFIX = ".yml"

/**
 * The crates of the crates folder. Each load converts the currency amounts of a crate file older than
 * [CrateFileUpgrades.CURRENT_VERSION] as [amountUnits] says, and then lets [amountUnits] end the conversion through
 * [CrateAmountUnits.finishWhenDone].
 */
class CrateManager(
    private val plugin: JavaPlugin,
    private val validator: ConfigValidator,
    private val amountUnits: CrateAmountUnits = CrateAmountUnits.none(),
    private val pluginConfigProvider: () -> PluginConfig,
) {
    private val crates = ConcurrentHashMap<String, CrateDefinition>()
    private val lastKnownGoodByFile = ConcurrentHashMap<String, CrateDefinition>()
    private val filePaths = ConcurrentHashMap<String, String>()
    private val itemProblems = ConcurrentHashMap<String, List<CrateItemProblem>>()

    fun byId(id: String): CrateDefinition? = crates[id]

    /** The path of the file the crate [id] in effect was loaded from, as `File(cratesFolder, name).path` writes it. */
    fun filePath(id: String): String? = filePaths[id]

    fun all(): Collection<CrateDefinition> = crates.values

    /** The custom items of the crate [crateId] that were not built when its items were last checked. */
    @VisibleForTesting
    internal fun itemProblems(crateId: String): List<CrateItemProblem> = itemProblems[crateId].orEmpty()

    fun load(): ReloadSummary = reload()

    /**
     * Reads every crate file of the crates folder through [CrateFileUpgrades.folder], which upgrades a file older than
     * [CrateFileUpgrades.CURRENT_VERSION] before it is parsed and refuses a newer one.
     *
     * A crate takes the id of its file name without the suffix, also in a subfolder, and every file of an id that more
     * than one file gives fails. A file that fails keeps the crate it last loaded. The outcomes are keyed by the path
     * of each file, as `File(cratesFolder, name).path` writes it. When the folder cannot be listed, the crates in
     * effect stay and the outcome of the folder is [ReloadFileStatus.FAILED].
     *
     * The custom items of every crate in effect are then checked through [CrateItemChecks]. An item that is not built
     * leaves its crate loaded, and menus show it as a placeholder. Each one is logged as a warning naming the file,
     * the setting, the item and the reason, and added to the warnings of its file in
     * [ReloadSummary.cratePerFileResults], except an item whose plugin is still loading its items: one line per such
     * plugin names the crates [recheckItems] checks once it has loaded them. The items whose plugin failed to build
     * them are given to [ItemFactory.failedAtLastCheck], so menus show their placeholder without building them again.
     */
    fun reload(): ReloadSummary {
        val cratesDir = File(plugin.dataFolder, "crates").apply { mkdirs() }
        val results = mutableMapOf<String, ValidationResult>()
        val parsed = sortedMapOf<String, CrateDefinition>()
        val recursive = pluginConfigProvider().crateScanRecursive
        val notes = mutableListOf<String>()
        val report = try {
            CrateFileUpgrades.folder(
                cratesDir.toPath(),
                plugin.logger,
                recursive,
                amountUnits.conversion(),
                notes::add,
                LogUtil::warn,
            )
                .loadReport { _, fileName, yaml ->
                    val file = File(cratesDir, fileName)
                    notes.forEach { LogUtil.warn("${file.path}: $it") }
                    notes.clear()
                    val crate = parseFile(file, crateIdOf(fileName), yaml, results)
                        .copy(contentHash = contentHash(file))
                    parsed[fileName] = crate
                    YamlFolder.Parsed(crate, emptyList())
                }
        } catch (failure: ConfigLoadException) {
            return folderUnreadable(cratesDir, failure.message.orEmpty())
        }
        amountUnits.finishWhenDone(recursive)

        val failures = sortedMapOf<String, String>()
        report.problems()
            .filter { it.severity() == ConfigProblem.Severity.ERROR }
            .forEach { problem ->
                val name = problem.file() ?: return@forEach
                val message = problem.message().removePrefix("$name: ").removePrefix(CrateFileUpgrades.UNKNOWN_UNIT_PREFIX)
                failures.merge(name, message) { first, next -> "$first; $next" }
            }
        val fileNames = (parsed.keys + failures.keys).toSortedSet()
        fileNames.filter { it.endsWith(CRATE_FILE_SUFFIX, ignoreCase = true) }
            .groupBy(::crateIdOf)
            .filterValues { it.size > 1 }
            .forEach { (id, names) ->
                val line = "the crate id $id comes from more than one file (${names.joinToString(", ")}); " +
                    "give each crate file its own name"
                names.forEach { name ->
                    parsed.remove(name)
                    failures.merge(name, line) { own, duplicate -> "$own; $duplicate" }
                }
            }

        var filesUpdated = 0
        var filesRetained = 0
        var filesFailed = 0
        val fileOutcomes = mutableMapOf<String, ReloadFileOutcome>()
        val seenPaths = mutableSetOf<String>()
        val activeByFile = mutableMapOf<String, CrateDefinition>()

        for (fileName in fileNames) {
            val filePath = File(cratesDir, fileName).path
            seenPaths += filePath
            val crate = parsed[fileName]
            if (crate != null) {
                lastKnownGoodByFile[filePath] = crate
                activeByFile[filePath] = crate
                filesUpdated++
                fileOutcomes[filePath] = ReloadFileOutcome(status = ReloadFileStatus.UPDATED, crateId = crate.id)
                continue
            }
            val details = failures[fileName]
            val retained = lastKnownGoodByFile[filePath]
            if (retained != null) {
                activeByFile[filePath] = retained
                filesRetained++
                fileOutcomes[filePath] = ReloadFileOutcome(
                    status = ReloadFileStatus.RETAINED_LAST_GOOD,
                    crateId = retained.id,
                    details = details,
                )
            } else {
                filesFailed++
                fileOutcomes[filePath] = ReloadFileOutcome(status = ReloadFileStatus.FAILED, details = details)
            }
        }

        val removedPaths = lastKnownGoodByFile.keys - seenPaths
        for (removed in removedPaths) {
            lastKnownGoodByFile.remove(removed)
            fileOutcomes[removed] = ReloadFileOutcome(
                status = ReloadFileStatus.REMOVED,
            )
        }

        crates.clear()
        activeByFile.values.forEach { crates[it.id] = it }
        filePaths.clear()
        activeByFile.forEach { (path, crate) -> filePaths[crate.id] = path }
        checkItems(activeByFile, results)
        val cratesFailed = filesFailed

        fileOutcomes.forEach { (path, outcome) ->
            when (outcome.status) {
                ReloadFileStatus.FAILED -> LogUtil.warn("Reload failed for $path :: ${outcome.details ?: "unknown error"}")
                ReloadFileStatus.RETAINED_LAST_GOOD -> LogUtil.warn("Reload retained last-known-good for $path :: ${outcome.details ?: "validation/parse failure"}")
                ReloadFileStatus.REMOVED -> LogUtil.info("Removed crate file from runtime: $path")
                ReloadFileStatus.UPDATED -> LogUtil.debug("Reload updated $path -> ${outcome.crateId}")
            }
        }

        return ReloadSummary(
            filesTotal = fileNames.size,
            filesUpdated = filesUpdated,
            filesRetained = filesRetained,
            filesFailed = filesFailed,
            filesRemoved = removedPaths.size,
            cratesLoaded = crates.size,
            cratesFailed = cratesFailed,
            cratePerFileResults = results,
            fileOutcomes = fileOutcomes,
        )
    }

    /**
     * Checks again the custom items of every crate in effect that names an item of [plugin], as [reload] checks them,
     * and gives the ids of those crates. An item that is not built is logged as a warning, as [reload] logs it, unless
     * the last check of its crate found it not built for the same reason. The items whose plugin failed to build them
     * are given to [ItemFactory.failedAtLastCheck] again.
     */
    fun recheckItems(plugin: CustomItemPlugin): Set<String> {
        val checked = sortedSetOf<String>()
        crates.values.filter { CrateItemChecks.usesPlugin(it, plugin) }.forEach { crate ->
            val previous = itemProblems[crate.id].orEmpty()
            val problems = CrateItemChecks.check(crate)
            if (problems.isEmpty()) itemProblems.remove(crate.id) else itemProblems[crate.id] = problems
            val path = filePaths[crate.id] ?: crate.id
            problems.filterNot { it.waiting || it in previous }
                .forEach { LogUtil.validationWarning(itemWarning(path, it)) }
            checked += crate.id
        }
        publishFailedItems()
        return checked
    }

    private fun checkItems(activeByFile: Map<String, CrateDefinition>, results: MutableMap<String, ValidationResult>) {
        itemProblems.clear()
        val waiting = sortedMapOf<String, MutableSet<String>>()
        activeByFile.forEach { (path, crate) ->
            val problems = CrateItemChecks.check(crate)
            if (problems.isEmpty()) return@forEach
            itemProblems[crate.id] = problems
            val warnings = problems.filterNot { it.waiting }.map { itemWarning(path, it) }
            warnings.forEach(LogUtil::validationWarning)
            if (warnings.isNotEmpty()) {
                val result = results[path] ?: ValidationResult(emptyList(), emptyList())
                results[path] = result.copy(warnings = result.warnings + warnings)
            }
            problems.filter { it.waiting }
                .forEach { waiting.getOrPut(it.item.plugin.plugin()) { sortedSetOf() } += crate.id }
        }
        waiting.forEach { (plugin, crateIds) ->
            LogUtil.info(
                "$plugin is still loading its items; the items of the crates ${crateIds.joinToString(", ")} " +
                    "are checked once it has loaded them",
            )
        }
        publishFailedItems()
    }

    private fun publishFailedItems() {
        ItemFactory.failedAtLastCheck(
            itemProblems.values.flatten()
                .filter { it.reason == CustomItems.Built.Reason.FAILED }
                .mapTo(HashSet()) { it.item },
        )
    }

    private fun itemWarning(path: String, problem: CrateItemProblem): ValidationWarning =
        ValidationWarning(path, problem.setting, "${problem.describe()}; menus show a placeholder in its place")

    private fun folderUnreadable(cratesDir: File, reason: String): ReloadSummary {
        LogUtil.warn("Reload failed for ${cratesDir.path} :: $reason; the loaded crates stay in effect")
        return ReloadSummary(
            filesTotal = 0,
            filesUpdated = 0,
            filesRetained = 0,
            filesFailed = 1,
            filesRemoved = 0,
            cratesLoaded = crates.size,
            cratesFailed = 1,
            cratePerFileResults = emptyMap(),
            fileOutcomes = mapOf(cratesDir.path to ReloadFileOutcome(status = ReloadFileStatus.FAILED, details = reason)),
        )
    }

    /** The [CrateContentHash] of [file]. Throws [ConfigLoadException] when the file cannot be read. */
    private fun contentHash(file: File): String = try {
        CrateContentHash.of(file.toPath())
    } catch (failure: IOException) {
        throw ConfigLoadException("could not read the file to hash its content: ${failure.message ?: failure.javaClass.simpleName}")
    }

    /** The crate id of the file [fileName], its path from the crates folder: the last part without the suffix. */
    private fun crateIdOf(fileName: String): String =
        fileName.substringAfterLast('/').dropLast(CRATE_FILE_SUFFIX.length)

    /**
     * Validates and parses one crate file. A file that fails throws [ConfigLoadException] with the reasons joined by
     * `; `. A [RuntimeException] other than [CrateConfigException] and [InvalidItemReferenceException] from the
     * validator or the parser is also logged with its stack trace and reported under `reload`.
     */
    private fun parseFile(
        file: File,
        id: String,
        yaml: YamlConfiguration,
        results: MutableMap<String, ValidationResult>,
    ): CrateDefinition {
        return try {
            val result = validator.validate(file, yaml)
            results[file.path] = result
            if (!result.isValid) {
                throw ConfigLoadException(result.errors.joinToString("; ") { it.message })
            }
            parseCrate(id, yaml)
        } catch (failure: CrateConfigException) {
            throw ConfigLoadException(failure.message.orEmpty())
        } catch (failure: InvalidItemReferenceException) {
            throw ConfigLoadException(failure.message.orEmpty())
        } catch (failure: RuntimeException) {
            LogUtil.error("reload", "Failed to load crate file ${file.path}", failure)
            throw ConfigLoadException(failure.message ?: failure.javaClass.simpleName)
        }
    }

    private fun parseCrate(id: String, yaml: YamlConfiguration): CrateDefinition {
        val selection = SelectionDefinition(
            mode = SelectionMode.parse(yaml.getString("selection.mode")) ?: SelectionMode.WEIGHTED,
            structure = SelectionStructure.parse(yaml.getString("selection.structure")) ?: SelectionStructure.FLAT,
            allowEmpty = yaml.getBoolean("selection.allow-empty", false),
            emptyWeight = yaml.getInt("selection.empty-weight", 0),
        )
        val tiers = yaml.getConfigurationSection("tiers")
            ?.getKeys(false)
            ?.associateWith { tierId ->
                PrizeTier(
                    id = tierId,
                    displayName = yaml.getString("tiers.$tierId.name", tierId).orEmpty(),
                    weight = yaml.getInt("tiers.$tierId.weight", 1),
                )
            }
            .orEmpty()

        val prizeSection = yaml.getConfigurationSection("prizes")
            ?: throw CrateConfigException("Missing prizes section for $id")
        val prizes = prizeSection.getKeys(false).map { key ->
            val path = "prizes.$key"
            Prize(
                id = key,
                name = yaml.getString("$path.name", key).orEmpty(),
                tier = yaml.getString("$path.tier"),
                weight = yaml.getInt("$path.weight", 0),
                chance = (yaml.get("$path.chance") as? Number)?.toDouble(),
                broadcast = yaml.getBoolean("$path.broadcast", false),
                broadcastMessage = yaml.getString("$path.broadcastMessage", "").orEmpty(),
                items = PrizeItems.parse(yaml.getList("$path.items")),
                commands = yaml.getStringList("$path.commands"),
                messages = yaml.getStringList("$path.messages"),
                grants = parsePrizeGrants(path, yaml.getMapList("$path.grants")),
            )
        }

        val cmdRaw = yaml.get("key.customModelData")
        val customModelData = when (cmdRaw) {
            is Number -> listOf(cmdRaw.toFloat())
            is List<*> -> cmdRaw.mapNotNull { (it as? Number)?.toFloat() }
            else -> emptyList()
        }

        val keyMaterial = Material.matchMaterial(yaml.getString("key.material", "TRIPWIRE_HOOK").orEmpty())
            ?: Material.TRIPWIRE_HOOK
        val keyProvider = KeyProvider.parse(yaml.getString("key.provider")) ?: KeyProvider.Vanilla

        val crate = CrateDefinition(
            id = id,
            crateVersion = yaml.getInt(CrateFileUpgrades.VERSION_KEY, CrateFileUpgrades.CURRENT_VERSION),
            name = yaml.getString("name", id).orEmpty(),
            type = CrateType.Unknown,
            requiredKeys = yaml.getInt("requiredKeys", 1),
            maxPulls = yaml.getInt("maxPulls", -1),
            cooldown = Durations.parseOrNull(yaml.getString("cooldown", "0s"))?.toKotlinDuration() ?: Duration.ZERO,
            allowedWorlds = normalizeWorlds(yaml.getStringList("allowedWorlds").toSet()),
            lifecycle = parseLifecycle(yaml),
            requirements = parseRequirements(yaml),
            costs = parseCrateCosts(yaml.getMapList("costs")),
            animation = parseAnimationConfig(yaml),
            preview = parsePreviewConfig(yaml),
            interaction = parseInteractionConfig(yaml),
            pityConfig = yaml.getConfigurationSection("pity")?.let { pity ->
                PityConfig(
                    enabled = pity.getBoolean("enabled", false),
                    opensRequired = pity.getInt("opensRequired", 0),
                    guaranteedTier = pity.getString("guaranteedTier", "").orEmpty(),
                )
            },
            keyDefinition = KeyDefinition(
                name = yaml.getString("key.name", "<yellow>$id Key</yellow>").orEmpty(),
                lore = yaml.getStringList("key.lore"),
                material = keyMaterial,
                customModelData = customModelData,
                customItemId = yaml.getString("key.customItemId"),
                provider = keyProvider,
                providerItemId = yaml.getString("key.providerItemId"),
                glowing = yaml.getBoolean("key.glowing", false),
            ),
            prizes = prizes,
            tiers = tiers,
            selection = selection,
            display = parseDisplayConfig(yaml),
        )
        return crate
    }

    private fun parseLifecycle(yaml: YamlConfiguration): CrateLifecycleConfig {
        val state = CrateState.parse(yaml.getString("state")) ?: CrateState.ACTIVE
        val seasonalWindows = yaml.getMapList("seasonal.windows").mapNotNull { raw ->
            val startsRaw = raw["starts"]?.toString() ?: return@mapNotNull null
            val endsRaw = raw["ends"]?.toString() ?: return@mapNotNull null
            val starts = runCatching { Instant.parse(startsRaw) }.getOrNull() ?: return@mapNotNull null
            val ends = runCatching { Instant.parse(endsRaw) }.getOrNull() ?: return@mapNotNull null
            if (!ends.isAfter(starts)) return@mapNotNull null
            SeasonalWindow(startsAt = starts, endsAt = ends)
        }
        return CrateLifecycleConfig(
            state = state,
            seasonalWindows = seasonalWindows,
        )
    }

    private fun parseRequirements(yaml: YamlConfiguration): CrateRequirements =
        CrateRequirements(
            permissions = CratePermissionRequirements(
                open = yaml.getStringList("requirements.permissions.open").map(String::trim).filter { it.isNotBlank() }.toSet(),
                preview = yaml.getStringList("requirements.permissions.preview").map(String::trim).filter { it.isNotBlank() }.toSet(),
                list = yaml.getStringList("requirements.permissions.list").map(String::trim).filter { it.isNotBlank() }.toSet(),
            ),
            regions = CrateRegionRequirements(
                allow = yaml.getStringList("requirements.regions.allow").map(String::trim).filter { it.isNotBlank() }.toSet(),
                deny = yaml.getStringList("requirements.regions.deny").map(String::trim).filter { it.isNotBlank() }.toSet(),
                requireWorldGuard = yaml.getBoolean("requirements.regions.requireWorldGuard", false),
            ),
        )

    private fun parseAnimationConfig(yaml: YamlConfiguration): CrateAnimationConfig? {
        if (!yaml.contains("animation")) return null
        return CrateAnimationConfig(
            enabled = yaml.getBoolean("animation.enabled", false),
            template = yaml.getString("animation.template", "csgo").orEmpty(),
            tickInterval = yaml.getInt("animation.tick-interval", 1).coerceAtLeast(1),
            durationTicks = yaml.getInt("animation.duration-ticks", 80).coerceAtLeast(1),
            spinSpeedMultiplier = yaml.getDouble("animation.spin-speed-multiplier", 1.0).coerceAtLeast(0.1),
            revealTailTicks = yaml.getInt("animation.reveal-tail-ticks", 5).coerceAtLeast(1),
            soundTick = yaml.getString("animation.sound-tick")?.takeIf { runCatching { Sound.valueOf(it) }.isSuccess },
            soundReveal = yaml.getString("animation.sound-reveal")?.takeIf { runCatching { Sound.valueOf(it) }.isSuccess },
            soundTickVolume = yaml.getDouble("animation.sound-tick-volume", 1.0).toFloat().coerceAtLeast(0f),
            soundTickPitch = yaml.getDouble("animation.sound-tick-pitch", 1.0).toFloat().coerceIn(CrateAnimationConfig.MIN_PITCH, CrateAnimationConfig.MAX_PITCH),
            soundTickPitchRise = yaml.getDouble("animation.sound-tick-pitch-rise", 0.0).toFloat()
                .coerceIn(CrateAnimationConfig.MIN_PITCH - CrateAnimationConfig.MAX_PITCH, CrateAnimationConfig.MAX_PITCH - CrateAnimationConfig.MIN_PITCH),
            soundRevealVolume = yaml.getDouble("animation.sound-reveal-volume", 1.0).toFloat().coerceAtLeast(0f),
            soundRevealPitch = yaml.getDouble("animation.sound-reveal-pitch", 1.0).toFloat().coerceIn(CrateAnimationConfig.MIN_PITCH, CrateAnimationConfig.MAX_PITCH),
            skipPermission = yaml.getString("animation.skip-permission", "slate.animation.skip").orEmpty(),
            decoyCount = yaml.getInt("animation.decoy-count", 20).coerceAtLeast(0),
        )
    }

    private fun parsePreviewConfig(yaml: YamlConfiguration): CratePreviewConfig? {
        if (!yaml.contains("preview")) return null
        val raw = yaml.getString("preview.content-slots")
        val parsedSlots = if (raw != null) SlotRangeParser.parse(raw) else yaml.getIntegerList("preview.content-slots")
        return CratePreviewConfig(
            enabled = yaml.getBoolean("preview.enabled", true),
            rows = yaml.getInt("preview.rows", 6),
            borderMaterial = yaml.getString("preview.border-material", "BLACK_STAINED_GLASS_PANE").orEmpty(),
            contentSlots = parsedSlots.ifEmpty { CratePreviewConfig().contentSlots },
            navPrevSlot = yaml.getInt("preview.nav-prev-slot", 48),
            navNextSlot = yaml.getInt("preview.nav-next-slot", 50),
            navCloseSlot = yaml.getInt("preview.nav-close-slot", 49),
            infoSlot = yaml.getInt("preview.info-slot", 4),
            showChances = yaml.getBoolean("preview.show-chances", true),
            showTiers = yaml.getBoolean("preview.show-tiers", true),
        )
    }

    private fun parseInteractionConfig(yaml: YamlConfiguration): CrateInteractionConfig {
        val legacyLeftClickPreview = yaml.getBoolean("left-click-preview", false)
        val leftClickRaw = yaml.getString("left-click")
            ?: yaml.getString("interaction.left-click")
        val leftClickAction = when {
            legacyLeftClickPreview -> CrateLeftClickAction.OPEN_PREVIEW
            else -> CrateLeftClickAction.parse(leftClickRaw) ?: CrateLeftClickAction.NONE
        }
        return CrateInteractionConfig(leftClickAction = leftClickAction)
    }

    private fun parseDisplayConfig(yaml: YamlConfiguration): CrateDisplayConfig {
        val itemMaterial = Material.matchMaterial(yaml.getString("display.item.material", "CHEST").orEmpty())
            ?: Material.CHEST
        return CrateDisplayConfig(
            enabled = yaml.getBoolean("display.enabled", false),
            crateName = yaml.getString("name")?.takeIf { it.isNotBlank() },
            viewRange = yaml.getDouble("display.view-range", 32.0).toFloat().coerceIn(1.0f, 128.0f),
            billboard = parseBillboard(yaml.getString("display.billboard")) ?: Display.Billboard.CENTER,
            item = CrateItemDisplayConfig(
                enabled = yaml.getBoolean("display.item.enabled", true),
                material = itemMaterial,
                heightOffset = yaml.getDouble("display.item.height-offset", 1.85),
                scale = yaml.getDouble("display.item.scale", 0.75).toFloat().coerceIn(0.05f, 8.0f),
                transform = parseItemTransform(yaml.getString("display.item.transform")) ?: ItemDisplay.ItemDisplayTransform.FIXED,
            ),
            lineSpacing = yaml.getDouble("display.line-spacing", 0.28).coerceIn(0.05, 2.0),
            lines = yaml.getStringList("display.lines"),
        )
    }

    private fun parseBillboard(raw: String?): Display.Billboard? = when (raw?.trim()?.lowercase()) {
        null, "" -> null
        "fixed" -> Display.Billboard.FIXED
        "vertical" -> Display.Billboard.VERTICAL
        "horizontal" -> Display.Billboard.HORIZONTAL
        "center", "centre" -> Display.Billboard.CENTER
        else -> null
    }

    private fun parseItemTransform(raw: String?): ItemDisplay.ItemDisplayTransform? =
        ItemDisplay.ItemDisplayTransform.entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }

    private fun normalizeWorlds(input: Set<String>): Set<String> {
        if (input.isEmpty()) return emptySet()
        return input.flatMap { world ->
            val normalized = world.trim()
            if (normalized.isBlank()) return@flatMap emptySet<String>()
            val namespaced = if (":" in normalized) normalized else "minecraft:$normalized"
            when (normalized.lowercase()) {
                "world", "minecraft:world", "minecraft:overworld" -> setOf("world", "minecraft:world", "minecraft:overworld")
                "world_nether", "minecraft:world_nether", "minecraft:the_nether" -> setOf("world_nether", "minecraft:world_nether", "minecraft:the_nether")
                "world_the_end", "minecraft:world_the_end", "minecraft:the_end" -> setOf("world_the_end", "minecraft:world_the_end", "minecraft:the_end")
                else -> setOf(normalized, namespaced)
            }
        }.toSet()
    }

    private fun parseCrateCosts(raw: List<Map<*, *>>): List<CrateCost> =
        raw.mapIndexedNotNull { index, entry ->
            currencyEntry(entry, "costs[$index]") { amount, setting ->
                CrateCost.CurrencyCost(amount = amount, setting = setting)
            }
        }

    private fun parsePrizeGrants(prizePath: String, raw: List<Map<*, *>>): List<PrizeGrant> =
        raw.mapIndexedNotNull { index, entry ->
            currencyEntry(entry, "$prizePath.grants[$index]") { amount, setting ->
                PrizeGrant.CurrencyGrant(amount = amount, setting = setting)
            }
        }

    /**
     * Builds the cost or grant of a `type: currency` entry at [path], or gives null for an entry of another type or
     * one whose amount is not a number. [ConfigValidator] refuses a file with such an entry before it is parsed.
     */
    private fun <T> currencyEntry(
        entry: Map<*, *>,
        path: String,
        build: (amount: java.math.BigDecimal, setting: String) -> T,
    ): T? {
        if (entry["type"]?.toString()?.lowercase() != "currency") return null
        val amount = MoneyAmounts.parse(entry["amount"]) ?: return null
        return build(amount, "$path.amount")
    }
}
