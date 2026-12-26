package so.alaz.slate.config

import java.io.File
import java.time.Instant
import kotlin.math.abs
import org.bukkit.NamespacedKey
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.ItemDisplay
import org.bukkit.Sound
import so.alaz.slate.economy.MoneyAmounts
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.PrizeItems
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.probability.SelectionMode
import so.alaz.slate.probability.SelectionStructure
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.platform.Durations

/** The shortest `database.connection-timeout-ms` Taffy's connection pool accepts. */
private const val MIN_CONNECTION_TIMEOUT_MS = 250L

class ConfigValidator {
    fun validate(file: File, config: YamlConfiguration): ValidationResult {
        val errors = mutableListOf<ValidationError>()
        val warnings = mutableListOf<ValidationWarning>()

        if (file.name == "config.yml") {
            validateRootConfig(file, config, errors)
            return ValidationResult(errors, warnings)
        }

        val expectedId = file.nameWithoutExtension
        val configuredId = config.getString("id")
        if (configuredId != null && configuredId != expectedId) {
            warnings += ValidationWarning(file.path, "id", "id does not match filename; filename will be used")
        }

        val state = config.getString("state", "active")
        if (state !in setOf("active", "disabled", "hidden", "archived", "seasonal")) {
            errors += ValidationError(file.path, "state", "state must be active, disabled, hidden, archived, or seasonal")
        }
        validateSeasonalFields(file, config, state, errors)

        if (config.getString("name").isNullOrBlank()) {
            errors += ValidationError(file.path, "name", "name must not be blank")
        }

        val language = config.getString("language")
        if (language != null && language.isBlank()) {
            errors += ValidationError(file.path, "language", "language must not be blank")
        }

        val requiredKeys = config.getInt("required-keys", 1)
        if (requiredKeys < 1) errors += ValidationError(file.path, "required-keys", "required-keys must be >= 1")

        val maxPulls = config.getInt("max-pulls", -1)
        if (maxPulls < -1) errors += ValidationError(file.path, "max-pulls", "max-pulls must be -1 or greater")

        if (Durations.parseOrNull(config.getString("cooldown", "0s")) == null) {
            errors += ValidationError(file.path, "cooldown", "cooldown must be ${Durations.EXPECTED}")
        }

        val mode = SelectionMode.parse(config.getString("selection.mode"))
        if (mode == null) {
            errors += ValidationError(file.path, "selection.mode", "selection.mode must be weighted or percent")
        }

        val structure = SelectionStructure.parse(config.getString("selection.structure"))
        if (structure == null) {
            errors += ValidationError(file.path, "selection.structure", "selection.structure must be flat or tiers")
        }

        val allowEmpty = config.getBoolean("selection.allow-empty", false)
        val emptyWeight = config.getInt("selection.empty-weight", 0)
        if (emptyWeight < 0) {
            errors += ValidationError(file.path, "selection.empty-weight", "selection.empty-weight must be >= 0")
        }

        val prizesSection = config.getConfigurationSection("prizes")
        val prizeKeys = prizesSection?.getKeys(false).orEmpty()
        if (prizesSection == null || prizeKeys.isEmpty()) {
            errors += ValidationError(file.path, "prizes", "at least one prize is required")
        } else {
            var totalPercent = 0.0
            var totalWeighted = 0
            prizeKeys.forEach { key ->
                val path = "prizes.$key"
                val hasWeight = config.contains("$path.weight")
                val hasChance = config.contains("$path.chance")
                val weight = config.getInt("$path.weight", 0)
                val chance = (config.get("$path.chance") as? Number)?.toDouble()

                if (hasWeight && hasChance) {
                    errors += ValidationError(file.path, path, "prize cannot define both weight and chance")
                }

                when (mode) {
                    SelectionMode.WEIGHTED -> {
                        if (!hasWeight) {
                            errors += ValidationError(file.path, "$path.weight", "weight is required in weighted mode")
                        } else if (weight <= 0) {
                            errors += ValidationError(file.path, "$path.weight", "weight must be > 0 in weighted mode")
                        }
                        if (hasChance) {
                            errors += ValidationError(file.path, "$path.chance", "chance is not allowed in weighted mode")
                        }
                        totalWeighted += weight.coerceAtLeast(0)
                    }

                    SelectionMode.PERCENT -> {
                        if (!hasChance || chance == null) {
                            errors += ValidationError(file.path, "$path.chance", "chance is required in percent mode")
                        } else {
                            if (chance <= 0.0) {
                                errors += ValidationError(file.path, "$path.chance", "chance must be > 0 in percent mode")
                            }
                            if (chance > 100.0) {
                                errors += ValidationError(file.path, "$path.chance", "chance must be <= 100")
                            }
                            totalPercent += chance.coerceAtLeast(0.0)
                        }
                        if (hasWeight) {
                            errors += ValidationError(file.path, "$path.weight", "weight is not allowed in percent mode")
                        }
                    }

                    null -> Unit
                }

                val itemsRaw = config.getList("$path.items").orEmpty()
                errors += validatePrizeItems(file.path, path, itemsRaw, warnings)
                val commands = config.getStringList("$path.commands")
                val messages = config.getStringList("$path.messages")
                val grantErrors = validateCurrencyEntries(
                    filePath = file.path,
                    list = config.getMapList("$path.grants"),
                    rootPath = "$path.grants",
                    amountLabel = "grant",
                )
                errors += grantErrors
                if (itemsRaw.isEmpty() && commands.isEmpty() && messages.isEmpty() && grantErrors.isEmpty() && config.getMapList("$path.grants").isEmpty()) {
                    errors += ValidationError(file.path, path, "prize must define at least one of items/commands/messages/grants")
                }
                if (config.contains("$path.minRange") || config.contains("$path.maxRange")) {
                    errors += ValidationError(file.path, path, "minRange/maxRange is not supported")
                }
            }

            if (mode == SelectionMode.PERCENT) {
                val epsilon = 1.0e-6
                if (!allowEmpty && abs(totalPercent - 100.0) > epsilon) {
                    errors += ValidationError(
                        file.path,
                        "prizes",
                        "percent mode total chance must equal 100 (actual=$totalPercent)",
                    )
                }
                if (allowEmpty && totalPercent > 100.0 + epsilon) {
                    errors += ValidationError(
                        file.path,
                        "prizes",
                        "percent mode total chance cannot exceed 100 when allow-empty is enabled (actual=$totalPercent)",
                    )
                }
            }

            if (mode == SelectionMode.WEIGHTED && totalWeighted <= 0) {
                errors += ValidationError(file.path, "prizes", "weighted mode requires total weight > 0")
            }
        }

        val tierIds = config.getConfigurationSection("tiers")?.getKeys(false).orEmpty()
        if (structure == SelectionStructure.TIERS) {
            if (mode != SelectionMode.WEIGHTED) {
                errors += ValidationError(file.path, "selection.structure", "tiers structure is only supported for weighted mode")
            }
            if (allowEmpty) {
                errors += ValidationError(file.path, "selection.allow-empty", "allow-empty is not supported for tiered weighted mode")
            }
            if (tierIds.isEmpty()) {
                errors += ValidationError(file.path, "tiers", "tiers structure requires at least one tier")
            }

            tierIds.forEach { tierId ->
                val tierWeight = config.getInt("tiers.$tierId.weight", 0)
                if (tierWeight <= 0) {
                    errors += ValidationError(file.path, "tiers.$tierId.weight", "tier weight must be > 0")
                }
            }

            val rewardsByTier = mutableMapOf<String, Int>()
            prizeKeys.forEach { key ->
                val tier = config.getString("prizes.$key.tier")
                if (tier.isNullOrBlank()) {
                    errors += ValidationError(file.path, "prizes.$key.tier", "tier is required for tiered weighted structure")
                } else {
                    if (tier !in tierIds) {
                        errors += ValidationError(file.path, "prizes.$key.tier", "unknown tier '$tier'")
                    }
                    rewardsByTier[tier] = (rewardsByTier[tier] ?: 0) + 1
                }
            }
            tierIds.forEach { tierId ->
                if ((rewardsByTier[tierId] ?: 0) <= 0) {
                    errors += ValidationError(file.path, "tiers.$tierId", "tier '$tierId' has no rewards")
                }
            }
        }
        validatePity(file, config, structure, tierIds, prizeKeys, errors)

        val keyMaterial = config.getString("key.material")
        if (keyMaterial.isNullOrBlank() || Material.matchMaterial(keyMaterial) == null) {
            errors += ValidationError(file.path, "key.material", "invalid material")
        }

        validateKeyStrictFields(file, config, errors, warnings)
        validateRequirementFields(file, config, errors, warnings)
        errors += validateCurrencyEntries(
            filePath = file.path,
            list = config.getMapList("costs"),
            rootPath = "costs",
            amountLabel = "cost",
        )
        validateGuiFields(file, config, errors, warnings)
        validateInteractionFields(file, config, errors)
        validateDisplayFields(file, config, errors, warnings)

        if (config.contains("type")) {
            warnings += ValidationWarning(file.path, "type", "type is reserved in foundation and currently maps to Unknown")
        }

        return ValidationResult(errors, warnings)
    }

    /**
     * Rejects enabled pity on a crate whose selection.structure is flat, and enabled pity on a tiered crate whose
     * pity.guaranteed-tier is not a declared tier with at least one reward. Each error message ends with the fix.
     */
    private fun validatePity(
        file: File,
        config: YamlConfiguration,
        structure: SelectionStructure?,
        tierIds: Set<String>,
        prizeKeys: Set<String>,
        errors: MutableList<ValidationError>,
    ) {
        if (!config.getBoolean("pity.enabled", false)) return
        when (structure) {
            SelectionStructure.FLAT -> errors += ValidationError(
                file.path,
                "pity.enabled",
                "pity needs tiers and this crate's selection.structure is flat; " +
                    "set selection.structure to tiers and give pity.guaranteed-tier, or set pity.enabled to false",
            )

            SelectionStructure.TIERS -> {
                val guaranteedTier = config.getString("pity.guaranteed-tier")?.trim().orEmpty()
                val tiersWithRewards = prizeKeys
                    .mapNotNull { config.getString("prizes.$it.tier") }
                    .filter { it in tierIds }
                    .toSortedSet()
                if (guaranteedTier in tiersWithRewards) return
                val choices = if (tiersWithRewards.isEmpty()) "a tier with rewards" else "one of ${tiersWithRewards.joinToString(", ")}"
                val message = when {
                    guaranteedTier.isBlank() ->
                        "pity.guaranteed-tier is required when pity is enabled; set it to $choices"
                    guaranteedTier !in tierIds ->
                        "pity.guaranteed-tier '$guaranteedTier' is not a tier of this crate; set it to $choices, " +
                            "or add '$guaranteedTier' under tiers with at least one reward"
                    else ->
                        "pity.guaranteed-tier '$guaranteedTier' has no rewards; add a reward with tier: $guaranteedTier, " +
                            "or set it to $choices"
                }
                errors += ValidationError(file.path, "pity.guaranteed-tier", message)
            }

            null -> Unit
        }
    }

    private fun validateRootConfig(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
    ) {
        val maxBulkOpenAmount = config.getInt("max-bulk-open-amount", 10)
        if (maxBulkOpenAmount < 1) {
            errors += ValidationError(file.path, "max-bulk-open-amount", "max-bulk-open-amount must be >= 1")
        }

        val configVersion = config.getInt("config-version", 1)
        if (configVersion < 1) {
            errors += ValidationError(file.path, "config-version", "config-version must be >= 1")
        }

        validateDatabase(file, config, errors)

        val clickCooldownMs = config.getLong("gui.click-cooldown-ms", 100L)
        if (clickCooldownMs < 0L) {
            errors += ValidationError(file.path, "gui.click-cooldown-ms", "gui.click-cooldown-ms must be >= 0")
        }
        val animationTimeoutSeconds = config.getLong("gui.animation-timeout-seconds", 30L)
        if (animationTimeoutSeconds <= 0L) {
            errors += ValidationError(file.path, "gui.animation-timeout-seconds", "gui.animation-timeout-seconds must be > 0")
        }
        val closeSafeguard = config.getString("gui.animation-close-safeguard")
        if (closeSafeguard != null && AnimationCloseSafeguard.parse(closeSafeguard) == null) {
            errors += ValidationError(
                file.path,
                "gui.animation-close-safeguard",
                "gui.animation-close-safeguard must be complete-on-close or prevent-close-until-complete",
            )
        }
        val menuRows = config.getInt("gui.menu.rows", 4)
        if (menuRows !in 1..6) {
            errors += ValidationError(file.path, "gui.menu.rows", "gui.menu.rows must be between 1 and 6")
        }
        val menuBorder = config.getString("gui.menu.border-material")
        if (!menuBorder.isNullOrBlank() && Material.matchMaterial(menuBorder) == null) {
            errors += ValidationError(file.path, "gui.menu.border-material", "invalid material")
        }
        val crateSlots = SlotRangeParser.parse(config.getString("gui.menu.crate-slots"))
        val maxSlot = (menuRows * 9) - 1
        if (crateSlots.any { it !in 0..maxSlot }) {
            errors += ValidationError(file.path, "gui.menu.crate-slots", "all gui.menu.crate-slots must be between 0 and $maxSlot")
        }
        if (crateSlots.size != crateSlots.toSet().size) {
            errors += ValidationError(file.path, "gui.menu.crate-slots", "gui.menu.crate-slots must be unique")
        }

        val breakConfirmWindowSeconds = config.getLong("anchors.break-confirmation.window-seconds", 5L)
        if (breakConfirmWindowSeconds <= 0L) {
            errors += ValidationError(
                file.path,
                "anchors.break-confirmation.window-seconds",
                "anchors.break-confirmation.window-seconds must be > 0",
            )
        }

        val inventoryFull = config.get("keys.inventory-full")
        if (inventoryFull != null && (inventoryFull !is String || InventoryFull.parse(inventoryFull) == null)) {
            errors += ValidationError(
                file.path,
                "keys.inventory-full",
                "keys.inventory-full must be ${InventoryFull.entries.joinToString(" or ") { it.id }}",
            )
        }

        val crateVersions = config.get("backups.crate-versions")
        if (crateVersions != null &&
            (crateVersions !is Int || crateVersions !in BackupsConfig.MIN_CRATE_VERSIONS..BackupsConfig.MAX_CRATE_VERSIONS)
        ) {
            errors += ValidationError(
                file.path,
                "backups.crate-versions",
                "backups.crate-versions must be a whole number from ${BackupsConfig.MIN_CRATE_VERSIONS} to " +
                    "${BackupsConfig.MAX_CRATE_VERSIONS}",
            )
        }

        val automaticCopies = config.get("backups.automatic-copies")
        if (automaticCopies != null &&
            (
                automaticCopies !is Int ||
                    automaticCopies !in BackupsConfig.MIN_AUTOMATIC_COPIES..BackupsConfig.MAX_AUTOMATIC_COPIES
                )
        ) {
            errors += ValidationError(
                file.path,
                "backups.automatic-copies",
                "backups.automatic-copies must be a whole number from ${BackupsConfig.MIN_AUTOMATIC_COPIES} to " +
                    "${BackupsConfig.MAX_AUTOMATIC_COPIES}",
            )
        }
    }

    /**
     * Checks that `database.type` names a [DatabaseType]. For a server type it also checks that the host, the
     * database name and the user are set, the port is 0 to 65535, `ssl-mode` names a [DatabaseSslMode], the pool
     * holds 1 or more connections, the connection timeout is 250 milliseconds or more and `async-threads` is 1 to
     * `pool-size`. SQLite reads none of those keys, so they are not checked for it.
     */
    private fun validateDatabase(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
    ) {
        val type = DatabaseType.parse(config.getString("database.type", DatabaseType.SQLITE.id).orEmpty())
        if (type == null) {
            errors += ValidationError(
                file.path,
                "database.type",
                "database.type must be one of: ${DatabaseType.IDS.joinToString()}",
            )
            return
        }
        if (!type.isServer) {
            return
        }
        for (key in listOf("database.host", "database.name", "database.user")) {
            if (config.getString(key).isNullOrBlank()) {
                errors += ValidationError(file.path, key, "$key is required for ${type.id}")
            }
        }
        if (config.getInt("database.port", 0) !in 0..65535) {
            errors += ValidationError(file.path, "database.port", "database.port must be between 0 and 65535")
        }
        val sslMode = config.getString("database.ssl-mode")
        if (sslMode != null && DatabaseSslMode.parse(sslMode) == null) {
            errors += ValidationError(
                file.path,
                "database.ssl-mode",
                "database.ssl-mode must be one of: ${DatabaseSslMode.IDS.joinToString()}",
            )
        }
        val poolSize = config.getInt("database.pool-size", 10)
        if (poolSize < 1) {
            errors += ValidationError(file.path, "database.pool-size", "database.pool-size must be >= 1")
        }
        if (config.getLong("database.connection-timeout-ms", 30_000L) < MIN_CONNECTION_TIMEOUT_MS) {
            errors += ValidationError(
                file.path,
                "database.connection-timeout-ms",
                "database.connection-timeout-ms must be >= $MIN_CONNECTION_TIMEOUT_MS",
            )
        }
        val asyncThreads = config.getInt("database.async-threads", 2)
        if (asyncThreads < 1) {
            errors += ValidationError(file.path, "database.async-threads", "database.async-threads must be >= 1")
        } else if (poolSize >= 1 && asyncThreads > poolSize) {
            errors += ValidationError(
                file.path,
                "database.async-threads",
                "database.async-threads must not be above database.pool-size ($poolSize)",
            )
        }
    }

    private fun validateKeyStrictFields(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
        warnings: MutableList<ValidationWarning>,
    ) {
        val providerRaw = config.getString("key.provider")
        val itemId = config.getString("key.item-id")?.trim().orEmpty()
        val provider = KeyProvider.of(providerRaw, itemId)
        if (provider == null) {
            errors += ValidationError(
                file.path,
                "key.provider",
                "key.provider must be one of: ${KeyProvider.accepted()}",
            )
        }
        val keyPlugin = provider?.plugin
        if (keyPlugin != null && itemId.isBlank()) {
            errors += ValidationError(
                file.path,
                "key.item-id",
                "key.item-id is required when key.provider is '${provider.providerId}'; expected ${CustomItemReference.expectedForm(keyPlugin)}",
            )
        } else if (keyPlugin != null) {
            try {
                CustomItemReference.of(keyPlugin, itemId)
            } catch (invalid: InvalidItemReferenceException) {
                errors += ValidationError(file.path, "key.item-id", "key.item-id: ${invalid.message}")
            }
        }
        if (provider == KeyProvider.Vanilla && itemId.isNotBlank()) {
            val reason = if (providerRaw.isNullOrBlank()) {
                "key.item-id '$itemId' names no item plugin and is ignored; write it as <plugin>:<id>, such as " +
                    "nexo:ruby, or set key.provider"
            } else {
                "key.item-id is ignored when key.provider is vanilla"
            }
            warnings += ValidationWarning(file.path, "key.item-id", reason)
        }

        if (config.contains("key.custom-model-data")) {
            val raw = config.get("key.custom-model-data")
            when (raw) {
                is Number -> {
                    val value = raw.toFloat()
                    if (!value.isFinite()) {
                        errors += ValidationError(file.path, "key.custom-model-data", "custom-model-data must be finite numbers")
                    }
                }

                is List<*> -> {
                    if (raw.isEmpty()) {
                        warnings += ValidationWarning(file.path, "key.custom-model-data", "custom-model-data list is empty; strict key matching may reject keys without explicit model data")
                    }
                    raw.forEachIndexed { index, value ->
                        val number = value as? Number
                        if (number == null || !number.toFloat().isFinite()) {
                            errors += ValidationError(
                                file.path,
                                "key.custom-model-data[$index]",
                                "custom-model-data entries must be finite numbers",
                            )
                        }
                    }
                }

                else -> {
                    errors += ValidationError(
                        file.path,
                        "key.custom-model-data",
                        "custom-model-data must be a number or list of numbers",
                    )
                }
            }
        }

        val itemModel = config.getString("key.item-model")?.trim().orEmpty()
        if (itemModel.isNotBlank() && NamespacedKey.fromString(itemModel) == null) {
            warnings += ValidationWarning(
                file.path,
                "key.item-model",
                "item-model should be a valid namespaced key (e.g. namespace:item_id); strict key matching may reject malformed ids",
            )
        }
    }

    private fun validatePrizeItems(
        filePath: String,
        prizePath: String,
        itemsRaw: List<*>,
        warnings: MutableList<ValidationWarning>,
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        itemsRaw.forEachIndexed { index, entry ->
            val path = "$prizePath.items[$index]"
            when (entry) {
                is String -> {
                    if (entry.isBlank()) {
                        errors += ValidationError(filePath, path, "item string must not be blank")
                    }
                }

                is Map<*, *> -> {
                    val material = (entry["material"] as? String).orEmpty()
                    val provider = (entry["provider"] as? String).orEmpty()
                    val itemId = (entry["item-id"] as? String).orEmpty()
                    val serialized = (entry["serialized"] as? String).orEmpty()
                    val amount = (entry["amount"] as? Number)?.toInt() ?: 1
                    if (amount <= 0) {
                        errors += ValidationError(filePath, "$path.amount", "amount must be > 0")
                    }
                    var refused = false
                    val customItem = try {
                        PrizeItems.customItemOf(provider, itemId)
                    } catch (invalid: InvalidItemReferenceException) {
                        val unknownProvider = provider.isNotBlank() &&
                            !provider.trim().equals("vanilla", ignoreCase = true) &&
                            CustomItemPlugin.byKey(provider) == null
                        val keyPath = if (unknownProvider) "$path.provider" else "$path.item-id"
                        errors += ValidationError(filePath, keyPath, "$keyPath: ${invalid.message}")
                        refused = true
                        null
                    }
                    if (!refused && customItem == null && itemId.isNotBlank() && provider.isBlank()) {
                        warnings += ValidationWarning(
                            filePath,
                            "$path.item-id",
                            "item-id '$itemId' names no item plugin and is ignored; write it as <plugin>:<id>, such as nexo:ruby",
                        )
                    }
                    if (!refused && material.isBlank() && serialized.isBlank() && customItem == null) {
                        errors += ValidationError(
                            filePath,
                            path,
                            "item map requires serialized, material, or item-id as <plugin>:<id>",
                        )
                    }
                    val modelData = entry["custom-model-data"]
                    if (modelData != null && modelData !is Number && (modelData !is List<*> || modelData.any { it !is Number })) {
                        warnings += ValidationWarning(
                            filePath,
                            "$path.custom-model-data",
                            "custom-model-data must be a number or a list of numbers; what is not a number is ignored",
                        )
                    }
                    val itemModel = (entry["item-model"] as? String)?.trim().orEmpty()
                    if (itemModel.isNotEmpty() && NamespacedKey.fromString(itemModel) == null) {
                        warnings += ValidationWarning(
                            filePath,
                            "$path.item-model",
                            "item-model '$itemModel' is not a namespaced key, such as minecraft:diamond, and is ignored",
                        )
                    }
                    if (material.isNotBlank() && Material.matchMaterial(material) == null) {
                        errors += ValidationError(filePath, "$path.material", "invalid material '$material'")
                    }
                }

                else -> {
                    errors += ValidationError(filePath, path, "item must be string or map")
                }
            }
        }
        return errors
    }

    private fun validateSeasonalFields(
        file: File,
        config: YamlConfiguration,
        state: String?,
        errors: MutableList<ValidationError>,
    ) {
        if (!state.equals("seasonal", ignoreCase = true)) return
        val windows = config.getMapList("seasonal.windows")
        if (windows.isEmpty()) {
            errors += ValidationError(file.path, "seasonal.windows", "seasonal crates must define at least one seasonal window")
            return
        }
        windows.forEachIndexed { index, raw ->
            val path = "seasonal.windows[$index]"
            val startsRaw = raw["starts"]?.toString()
            val endsRaw = raw["ends"]?.toString()
            val starts = runCatching { startsRaw?.let(Instant::parse) }.getOrNull()
            val ends = runCatching { endsRaw?.let(Instant::parse) }.getOrNull()
            if (starts == null) {
                errors += ValidationError(file.path, "$path.starts", "starts must be an ISO-8601 instant")
            }
            if (ends == null) {
                errors += ValidationError(file.path, "$path.ends", "ends must be an ISO-8601 instant")
            }
            if (starts != null && ends != null && !ends.isAfter(starts)) {
                errors += ValidationError(file.path, path, "seasonal window end must be after start")
            }
        }
    }

    private fun validateRequirementFields(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
        warnings: MutableList<ValidationWarning>,
    ) {
        validatePermissionList(file, config.getStringList("requirements.permissions.open"), "requirements.permissions.open", errors)
        validatePermissionList(file, config.getStringList("requirements.permissions.preview"), "requirements.permissions.preview", errors)
        validatePermissionList(file, config.getStringList("requirements.permissions.list"), "requirements.permissions.list", errors)

        val allow = config.getStringList("requirements.regions.allow")
        val deny = config.getStringList("requirements.regions.deny")
        val blankAllow = allow.any { it.isBlank() }
        val blankDeny = deny.any { it.isBlank() }
        if (blankAllow) {
            errors += ValidationError(file.path, "requirements.regions.allow", "region ids in allow must not be blank")
        }
        if (blankDeny) {
            errors += ValidationError(file.path, "requirements.regions.deny", "region ids in deny must not be blank")
        }
        val overlap = allow.map(String::lowercase).toSet().intersect(deny.map(String::lowercase).toSet())
        if (overlap.isNotEmpty()) {
            warnings += ValidationWarning(file.path, "requirements.regions", "allow/deny overlap for regions: ${overlap.joinToString(", ")}")
        }
    }

    private fun validatePermissionList(
        file: File,
        values: List<String>,
        path: String,
        errors: MutableList<ValidationError>,
    ) {
        if (values.any { it.isBlank() }) {
            errors += ValidationError(file.path, path, "permission entries must not be blank")
        }
    }

    private fun validateDisplayFields(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
        warnings: MutableList<ValidationWarning>,
    ) {
        if (!config.contains("display")) return

        val viewRange = config.getDouble("display.view-range", 32.0)
        if (viewRange <= 0.0) {
            errors += ValidationError(file.path, "display.view-range", "view-range must be greater than 0")
        }

        val billboard = config.getString("display.billboard")
        if (!billboard.isNullOrBlank() && billboard.lowercase() !in setOf("fixed", "vertical", "horizontal", "center", "centre")) {
            warnings += ValidationWarning(file.path, "display.billboard", "unknown billboard mode; center will be used")
        }

        val itemMaterial = config.getString("display.item.material")
        if (!itemMaterial.isNullOrBlank() && Material.matchMaterial(itemMaterial) == null) {
            warnings += ValidationWarning(file.path, "display.item.material", "invalid material; CHEST will be used")
        }

        val itemScale = config.getDouble("display.item.scale", 0.75)
        if (itemScale <= 0.0) {
            errors += ValidationError(file.path, "display.item.scale", "item scale must be greater than 0")
        }

        val transform = config.getString("display.item.transform")
        if (
            !transform.isNullOrBlank() &&
            ItemDisplay.ItemDisplayTransform.entries.none { it.name.equals(transform, ignoreCase = true) }
        ) {
            warnings += ValidationWarning(file.path, "display.item.transform", "unknown item transform; fixed will be used")
        }
    }

    private fun validateGuiFields(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
        warnings: MutableList<ValidationWarning>,
    ) {
        if (config.getBoolean("animation.enabled", false)) {
            val template = config.getString("animation.template", "csgo").orEmpty()
            if (template !in setOf("csgo", "slot-machine", "agency-pick")) {
                errors += ValidationError(file.path, "animation.template", "animation.template must be csgo, slot-machine, or agency-pick")
            }
            val tickInterval = config.getInt("animation.tick-interval", 1)
            if (tickInterval <= 0) {
                errors += ValidationError(file.path, "animation.tick-interval", "animation.tick-interval must be > 0")
            }
            val durationTicks = config.getInt("animation.duration-ticks", 80)
            if (durationTicks <= 0) {
                errors += ValidationError(file.path, "animation.duration-ticks", "animation.duration-ticks must be > 0")
            }
            val spinSpeedMultiplier = config.getDouble("animation.spin-speed-multiplier", 1.0)
            if (!spinSpeedMultiplier.isFinite() || spinSpeedMultiplier <= 0.0) {
                errors += ValidationError(
                    file.path,
                    "animation.spin-speed-multiplier",
                    "animation.spin-speed-multiplier must be a finite number > 0",
                )
            }
            val revealTailTicks = config.getInt("animation.reveal-tail-ticks", 5)
            if (revealTailTicks <= 0) {
                errors += ValidationError(file.path, "animation.reveal-tail-ticks", "animation.reveal-tail-ticks must be > 0")
            }
            val decoyCount = config.getInt("animation.decoy-count", 20)
            if (decoyCount < 0) {
                errors += ValidationError(file.path, "animation.decoy-count", "animation.decoy-count must be >= 0")
            }
            val skipPermission = config.getString("animation.skip-permission")
            if (skipPermission != null && skipPermission.isBlank()) {
                errors += ValidationError(file.path, "animation.skip-permission", "animation.skip-permission must not be blank")
            }
            validateSound(file, config.getString("animation.sound-tick"), "animation.sound-tick", warnings)
            validateSound(file, config.getString("animation.sound-reveal"), "animation.sound-reveal", warnings)
            val minPitch = CrateAnimationConfig.MIN_PITCH.toDouble()
            val maxPitch = CrateAnimationConfig.MAX_PITCH.toDouble()
            val soundRanges = listOf(
                Triple("animation.sound-tick-volume", 0.0..Double.MAX_VALUE, 1.0),
                Triple("animation.sound-reveal-volume", 0.0..Double.MAX_VALUE, 1.0),
                Triple("animation.sound-tick-pitch", minPitch..maxPitch, 1.0),
                Triple("animation.sound-reveal-pitch", minPitch..maxPitch, 1.0),
                Triple("animation.sound-tick-pitch-rise", (minPitch - maxPitch)..(maxPitch - minPitch), 0.0),
            )
            soundRanges.forEach { (path, range, default) ->
                if (!config.contains(path)) return@forEach
                val value = config.get(path) as? Number
                when {
                    value == null ->
                        warnings += ValidationWarning(file.path, path, "$path must be a number; using $default")
                    value.toDouble() !in range -> {
                        val limits = if (range.endInclusive == Double.MAX_VALUE) {
                            "0 or more"
                        } else {
                            "between ${range.start} and ${range.endInclusive}"
                        }
                        warnings += ValidationWarning(file.path, path, "$path must be $limits; the nearest limit is used")
                    }
                }
            }
        }

        if (config.contains("preview")) {
            val rows = config.getInt("preview.rows", 6)
            if (rows !in 1..6) {
                errors += ValidationError(file.path, "preview.rows", "preview.rows must be between 1 and 6")
            }
            val borderMaterial = config.getString("preview.border-material")
            if (!borderMaterial.isNullOrBlank() && Material.matchMaterial(borderMaterial) == null) {
                errors += ValidationError(file.path, "preview.border-material", "invalid material")
            }
            val rawSlots = config.getString("preview.content-slots")
            val contentSlots = if (rawSlots != null) SlotRangeParser.parse(rawSlots) else config.getIntegerList("preview.content-slots")
            val maxSlot = (rows * 9) - 1
            if (contentSlots.isEmpty()) {
                errors += ValidationError(file.path, "preview.content-slots", "preview.content-slots must define at least one slot")
            }
            if (contentSlots.any { it !in 0..maxSlot }) {
                errors += ValidationError(file.path, "preview.content-slots", "all preview.content-slots must be between 0 and $maxSlot")
            }
            if (contentSlots.size != contentSlots.toSet().size) {
                errors += ValidationError(file.path, "preview.content-slots", "preview.content-slots must be unique")
            }
            val navSlots = listOf(
                "preview.nav-prev-slot" to config.getInt("preview.nav-prev-slot", 48),
                "preview.nav-next-slot" to config.getInt("preview.nav-next-slot", 50),
                "preview.nav-close-slot" to config.getInt("preview.nav-close-slot", 49),
                "preview.info-slot" to config.getInt("preview.info-slot", 4),
            )
            navSlots.forEach { (path, slot) ->
                if (slot !in 0..maxSlot) {
                    errors += ValidationError(file.path, path, "$path must be between 0 and $maxSlot")
                }
            }
        }
    }

    private fun validateInteractionFields(
        file: File,
        config: YamlConfiguration,
        errors: MutableList<ValidationError>,
    ) {
        val leftClickAction = config.getString("left-click")
            ?: config.getString("interaction.left-click")
        if (leftClickAction != null && CrateLeftClickAction.parse(leftClickAction) == null) {
            errors += ValidationError(
                file.path,
                if (config.contains("left-click")) "left-click" else "interaction.left-click",
                "left-click action must be one of: none, open-preview",
            )
        }
    }

    private fun validateSound(
        file: File,
        raw: String?,
        path: String,
        warnings: MutableList<ValidationWarning>,
    ) {
        if (raw.isNullOrBlank()) return
        if (runCatching { Sound.valueOf(raw) }.isFailure) {
            warnings += ValidationWarning(file.path, path, "unknown sound '$raw'; sound will be ignored")
        }
    }

    /**
     * Checks each entry of a `costs` or `grants` list: its `type` is `currency`, its `provider`, when set, names the
     * Vault economy as [MoneyAmounts.isVault] reads it, its `currency`, when set, is lowercase snake_case, and its
     * `amount` is a number above zero once rounded to [MoneyAmounts.CHECK_SCALE] decimal places, in major units such
     * as `12.50`.
     */
    private fun validateCurrencyEntries(
        filePath: String,
        list: List<Map<*, *>>,
        rootPath: String,
        amountLabel: String,
    ): List<ValidationError> {
        val errors = mutableListOf<ValidationError>()
        list.forEachIndexed { index, entry ->
            val path = "$rootPath[$index]"
            val type = entry["type"]?.toString()?.lowercase()
            if (type != "currency") {
                errors += ValidationError(filePath, "$path.type", "only 'currency' is supported currently")
                return@forEachIndexed
            }
            val provider = entry["provider"]?.toString()
            if (!MoneyAmounts.isVault(provider)) {
                errors += ValidationError(
                    filePath,
                    "$path.provider",
                    "provider '${provider?.trim()}' is not supported; leave provider out, or set it to 'vault', to " +
                        "use the economy registered with Vault",
                )
            }
            val currency = entry["currency"]?.toString()?.trim().orEmpty()
            if (currency.isNotEmpty() && !CURRENCY_ID.matches(currency)) {
                errors += ValidationError(filePath, "$path.currency", "currency must be lowercase snake_case")
            }
            val raw = entry["amount"]
            val amount = MoneyAmounts.parse(raw)
            when {
                amount == null -> errors += ValidationError(
                    filePath,
                    "$path.amount",
                    "$amountLabel amount ${raw?.let { "'$it' " }.orEmpty()}must be a number of money, such as 12.50",
                )
                !MoneyAmounts.isPositive(amount) -> errors += ValidationError(
                    filePath,
                    "$path.amount",
                    "$amountLabel amount ${amount.toPlainString()} must be above 0 at ${MoneyAmounts.CHECK_SCALE} " +
                        "decimal places",
                )
            }
        }
        return errors
    }

    private companion object {
        val CURRENCY_ID = Regex("^[a-z][a-z0-9_]*$")
    }
}
