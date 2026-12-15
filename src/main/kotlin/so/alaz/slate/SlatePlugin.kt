package so.alaz.slate

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.time.Duration.Companion.seconds
import org.bukkit.plugin.ServicePriority
import org.bukkit.plugin.java.JavaPlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.WorldGuardRegionAccessService
import so.alaz.slate.display.DisplayFactory
import so.alaz.slate.display.DisplayService
import so.alaz.slate.economy.EconomyProviderResolver
import so.alaz.slate.economy.EconomyCurrencyFormatter
import so.alaz.slate.economy.SlateEconomyService
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.listener.CrateInteractListener
import so.alaz.slate.listener.DisplayLifecycleListener
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.PlayerCrateQueryService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.preview.PreviewGui
import so.alaz.slate.item.ItemPluginLoads
import so.alaz.slate.item.SlateCustomItems
import so.alaz.slate.key.HeldKeyGives
import so.alaz.slate.opening.OpeningPipeline
import so.alaz.slate.opening.OpenService
import so.alaz.slate.placeholder.PlaceholderQuitListener
import so.alaz.slate.placeholder.PlaceholderResolverService
import so.alaz.slate.prize.PrizeEngineImpl
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.slate.scheduler.ServerPlatform
import so.alaz.slate.scheduler.runOnPlayerThread
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.toStorageSettings
import so.alaz.slate.util.LogUtil
import so.alaz.slate.util.createPluginScope
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.Text

class SlatePlugin : JavaPlugin() {
    private val supervisorJob = SupervisorJob()
    val pluginScope: CoroutineScope = createPluginScope(supervisorJob)
    lateinit var errorReports: ErrorReports
        private set
    lateinit var scheduler: Scheduler
        private set
    lateinit var globalDispatcher: GlobalDispatcher
        private set

    lateinit var configManager: ConfigManager
        private set
    lateinit var crateManager: CrateManager
        private set
    lateinit var crateEligibilityService: CrateEligibilityService
        private set
    val regionAccess = WorldGuardRegionAccessService()
    lateinit var storageService: TaffyStorage
        private set
    lateinit var keyService: KeyServiceImpl
        private set
    lateinit var openService: OpenService
        private set
    lateinit var anchorService: AnchorService
        private set
    lateinit var displayService: DisplayService
        private set
    lateinit var guiService: GuiService
        private set
    lateinit var messages: SlateMessages
        private set
    lateinit var economyService: SlateEconomyService
        private set
    lateinit var claimService: ClaimService
        private set
    lateinit var playerCrateQueryService: PlayerCrateQueryService
        private set
    internal lateinit var heldKeyGives: HeldKeyGives
        private set

    /** Answers the `%slate_*%` placeholders from a cache, for [so.alaz.slate.placeholder.SlatePlaceholderExpansion]. */
    internal lateinit var placeholders: PlaceholderResolverService
        private set
    private lateinit var itemPluginLoads: ItemPluginLoads
    private lateinit var openingPipeline: OpeningPipeline
    private var placeholderExpansionHandle: Any? = null

    override fun onLoad() {
        SlateKeys.init(this)
    }

    override fun onEnable() {
        errorReports = ErrorReports()
        scheduler = Scheduler(this, errorReports)
        globalDispatcher = GlobalDispatcher(scheduler)
        configManager = ConfigManager(this, ConfigValidator())

        LogUtil.init(logger, errorReports) { configManager.current.debug }
        val configResult = configManager.load()
        LogUtil.info("Running on ${ServerPlatform.of(scheduler.mode())}")
        if (!configResult.isValid) {
            configResult.errors.forEach(LogUtil::validationError)
            server.pluginManager.disablePlugin(this)
            return
        }
        messages = SlateMessages.load(
            dataFolder.toPath(),
            { getResource("${SlateMessages.FOLDER}/en.yml") },
            logger,
            Text(logger),
            { configManager.current },
        ) { player, task -> scheduler.runOnPlayerThread(player, task) }
        if (configManager.current.addMissingLocaleKeys) {
            val added = messages.addMissingKeys()
            if (added.isNotEmpty()) {
                LogUtil.info("Added ${added.size} message(s) to ${SlateMessages.FOLDER}/en.yml")
            }
        }

        if (!startStorage()) {
            server.pluginManager.disablePlugin(this)
            return
        }
        val activeEconomyProvider = EconomyProviderResolver(server, configManager.current.currency).resolve()
        val currencyFormatter = EconomyCurrencyFormatter(configManager.current.currency.format)
        economyService = SlateEconomyService(
            activeProvider = activeEconomyProvider,
            defaultProviderId = activeEconomyProvider.id,
            defaultCurrencyId = configManager.current.currency.defaultCurrency,
            formatter = currencyFormatter,
        )
        LogUtil.info(
            "Economy provider selected: ${activeEconomyProvider.id} " +
                "(available=${activeEconomyProvider.isAvailable()}, " +
                "multiCurrency=${activeEconomyProvider.capabilities().supportsMultipleCurrencies})",
        )
        server.servicesManager.register(
            SlateEconomyService::class.java,
            economyService,
            this,
            ServicePriority.Normal,
        )

        itemPluginLoads = ItemPluginLoads(
            runGlobal = scheduler::global,
            recheck = { plugin -> if (this::crateManager.isInitialized) crateManager.recheckItems(plugin) else emptySet() },
            redraw = { crateIds ->
                if (this::guiService.isInitialized) {
                    guiService.refreshOpen { gui -> gui is PreviewGui && gui.crateId in crateIds }
                }
            },
            deliverHeld = ::deliverHeldKeyGives,
        )
        detectCustomItems()
        detectRegions()
        crateManager = CrateManager(this, ConfigValidator()) { configManager.current }
        crateEligibilityService = CrateEligibilityService(regionAccess)
        keyService = KeyServiceImpl(crateManager, storageService, globalDispatcher)
        val prizeEngine = PrizeEngineImpl()
        val pityTracker = StorageBackedPityTracker(storageService)
        openingPipeline = OpeningPipeline(
            keyService,
            prizeEngine,
            pityTracker,
            storageService,
            scheduler,
            crateEligibilityService,
            economyService,
        )
        openService = OpenService(crateManager, keyService, openingPipeline)
        anchorService = AnchorService(storageService)
        claimService = ClaimService(storageService, crateManager, scheduler)
        playerCrateQueryService = PlayerCrateQueryService(
            storage = storageService,
            crateManager = crateManager,
            keyService = keyService,
            anchorService = anchorService,
            claimService = claimService,
        )
        runBlocking {
            withTimeout(10.seconds) {
                anchorService.warmCache()
            }
        }
        seedDefaultCrateIfEmpty()

        val reloadSummary = crateManager.load()
        LogUtil.info("Loaded ${reloadSummary.cratesLoaded} crates (${reloadSummary.cratesFailed} failed)")
        displayService = DisplayService(
            scheduler,
            crateManager,
            anchorService,
            DisplayFactory(),
            pluginScope,
            messages::renderHologramLine,
        )
        displayService.cleanupAllStaleDisplays()
        displayService.reloadDisplays()
        guiService = GuiService(this, scheduler, globalDispatcher, pluginScope) { configManager.current }
        guiService.register()
        server.pluginManager.registerEvents(
            CrateInteractListener(pluginScope, keyService, openService, anchorService, scheduler) { configManager.current },
            this,
        )
        server.pluginManager.registerEvents(
            DisplayLifecycleListener(displayService),
            this,
        )
        heldKeyGives = HeldKeyGives(
            scope = pluginScope,
            keyService = keyService,
            crates = crateManager::byId,
            onlinePlayer = { id -> server.getPlayer(id) },
            loading = SlateCustomItems::loading,
        )
        server.pluginManager.registerEvents(heldKeyGives, this)

        SlateAPI.init(
            this,
            configManager,
            crateManager,
            crateEligibilityService,
            keyService,
            openService,
            storageService,
            anchorService,
            displayService,
            guiService,
            pluginScope,
            messages,
            economyService,
            claimService,
            playerCrateQueryService,
        )

        placeholders = PlaceholderResolverService(
            crates = crateManager::byId,
            keys = keyService,
            storage = storageService,
            anchors = anchorService,
            eligibility = crateEligibilityService,
            dispatcher = scheduler,
            scope = pluginScope,
            logger = logger,
            errors = errorReports,
        )
        val quitListener = PlaceholderQuitListener(placeholders) { scheduler.delayedGlobal(it, ONE_TICK) }
        server.pluginManager.registerEvents(quitListener, this)
        registerPlaceholderExpansion()
    }

    /** Disables every part [onEnable] built, through [shutDownSlate]. */
    override fun onDisable() {
        if (!this::errorReports.isInitialized) return
        shutDownSlate(
            logger = logger,
            errors = errorReports,
            unregisterPlaceholders = ::unregisterPlaceholderExpansion,
            clearPlaceholders = { if (this::placeholders.isInitialized) placeholders.clear() },
            guiService = if (this::guiService.isInitialized) guiService else null,
            displayService = if (this::displayService.isInitialized) displayService else null,
            scheduler = if (this::scheduler.isInitialized) scheduler else null,
            openingPipeline = if (this::openingPipeline.isInitialized) openingPipeline else null,
            claimService = if (this::claimService.isInitialized) claimService else null,
            closeHeldKeyGives = { if (this::heldKeyGives.isInitialized) heldKeyGives.close() },
            closeCustomItems = SlateCustomItems::close,
            storageService = if (this::storageService.isInitialized) storageService else null,
            scope = supervisorJob,
        )
        LogUtil.flushRepeats()
    }

    /**
     * Detects the custom item plugins through [SlateCustomItems.detect]. Once a plugin loads or reloads its items,
     * [ItemPluginLoads.itemsLoaded] checks the crate items again, redraws the open previews of the crates that use it
     * and gives the held physical key gives on the global region thread. Crate anchor displays are built from the
     * crate file alone, with no custom item, so they are not redrawn. Call on the server thread while Slate is enabled.
     */
    internal fun detectCustomItems() {
        SlateCustomItems.detect(this, errorReports) { plugin ->
            if (this::itemPluginLoads.isInitialized) itemPluginLoads.itemsLoaded(plugin)
        }
    }

    /** Detects WorldGuard through [WorldGuardRegionAccessService.detect]. Call on the server thread while Slate is enabled. */
    internal fun detectRegions() {
        regionAccess.detect(this, errorReports)
    }

    /** Drops every value the placeholder cache keeps, so the next request of each placeholder reads it again. */
    internal fun clearPlaceholderCache() {
        if (this::placeholders.isInitialized) placeholders.clear()
    }

    /** Gives every held physical key give whose item plugin has loaded its items, through [HeldKeyGives.deliverReady]. */
    internal fun deliverHeldKeyGives() {
        if (this::heldKeyGives.isInitialized) heldKeyGives.deliverReady()
    }

    /**
     * Starts [storageService] from the database config, waiting on the server thread up to [STORAGE_START_TIMEOUT].
     * Returns false, with the reason logged, when the config does not give valid settings or storage does not start.
     * A timeout and a failure [TaffyStorage.isDatabaseFailure] accepts are logged on one line and not reported; that
     * line of a failure holds the lines of [TaffyStorage.diagnostics].
     */
    private fun startStorage(): Boolean {
        val settings = try {
            configManager.current.database.toStorageSettings()
        } catch (invalid: IllegalArgumentException) {
            LogUtil.error("Cannot start the database: ${invalid.message}")
            return false
        }
        storageService = TaffyStorage(this, errorReports, settings)
        return try {
            runBlocking {
                withTimeout(STORAGE_START_TIMEOUT) {
                    storageService.initialize()
                }
            }
            true
        } catch (timeout: TimeoutCancellationException) {
            LogUtil.error("Cannot start the database: it did not start within ${STORAGE_START_TIMEOUT.inWholeSeconds} seconds")
            false
        } catch (failure: Exception) {
            if (TaffyStorage.isDatabaseFailure(failure)) {
                LogUtil.error("Cannot start the database. ${storageService.diagnostics().joinToString(" ") { it.plain() }}")
            } else {
                LogUtil.error("storage", "Cannot start the database", failure)
            }
            false
        }
    }

    private fun seedDefaultCrateIfEmpty() {
        val cratesDir = File(dataFolder, "crates").apply { mkdirs() }
        val hasAnyCrateYaml = cratesDir.walkTopDown()
            .any { it.isFile && it.extension.equals("yml", ignoreCase = true) }
        if (hasAnyCrateYaml) return
        val defaultCrates = listOf(
            "nebula_vault.yml",
            "inferno_cache.yml",
            "gilded_jackpot.yml",
            "deepsea_slots.yml",
            "shadow_contract.yml",
            "verdant_choice.yml",
        )
        defaultCrates.forEach { fileName ->
            saveResource("crates/$fileName", false)
        }
        LogUtil.info("Seeded ${defaultCrates.size} default crates into crates/")
    }

    private fun registerPlaceholderExpansion() {
        if (server.pluginManager.getPlugin("PlaceholderAPI") == null) {
            LogUtil.info("PlaceholderAPI not detected; %slate_*% placeholders disabled")
            return
        }
        val expansion = runCatching {
            val expansionClass = Class.forName("so.alaz.slate.placeholder.SlatePlaceholderExpansion")
            val constructor = expansionClass.getConstructor(SlatePlugin::class.java)
            constructor.newInstance(this)
        }.onFailure {
            LogUtil.error("placeholder", "PlaceholderAPI detected but Slate expansion class failed to load", it)
        }.getOrNull() ?: return

        val registered = runCatching {
            val registerMethod = expansion.javaClass.getMethod("register")
            registerMethod.invoke(expansion) as? Boolean ?: false
        }.onFailure {
            LogUtil.error("placeholder", "PlaceholderAPI detected but Slate expansion registration failed", it)
        }.getOrDefault(false)

        if (!registered) {
            LogUtil.warn("PlaceholderAPI detected but Slate expansion failed to register")
            return
        }

        placeholderExpansionHandle = expansion
        LogUtil.info("Registered PlaceholderAPI expansion: %slate_*%")
    }

    private fun unregisterPlaceholderExpansion() {
        val expansion = placeholderExpansionHandle ?: return
        placeholderExpansionHandle = null
        expansion.javaClass.getMethod("unregister").invoke(expansion)
    }

    private companion object {
        val STORAGE_START_TIMEOUT = 30.seconds
        val ONE_TICK: java.time.Duration = java.time.Duration.ofMillis(50)
    }
}
