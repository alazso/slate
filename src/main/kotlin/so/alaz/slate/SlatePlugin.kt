package so.alaz.slate

import java.time.Instant
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import org.bukkit.plugin.java.JavaPlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.anchor.AnchorWorlds
import so.alaz.slate.crate.anchor.WorldFolders
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.crate.WorldGuardRegionAccessService
import so.alaz.slate.display.DisplayFactory
import so.alaz.slate.display.DisplayService
import so.alaz.slate.crate.CrateAmountUnits
import so.alaz.slate.economy.VaultStatus
import so.alaz.slate.integration.IntegrationStatuses
import so.alaz.slate.key.AuditedKeyService
import so.alaz.slate.key.KeyRecipeGuard
import so.alaz.slate.key.KeyServiceImpl
import so.alaz.slate.listener.AnchorProtectionListener
import so.alaz.slate.listener.AnchorWorldListener
import so.alaz.slate.listener.CrateInteractListener
import so.alaz.slate.listener.DisplayLifecycleListener
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.metrics.SlateMetrics
import so.alaz.slate.metrics.StartedMetrics
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.PendingClaimOffer
import so.alaz.slate.player.PlayerCrateQueryService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.preview.PreviewGui
import so.alaz.slate.item.ItemPluginLoads
import so.alaz.slate.item.SlateCustomItems
import so.alaz.slate.key.KeyGives
import so.alaz.slate.opening.OpeningPipeline
import so.alaz.slate.opening.OpenRecovery
import so.alaz.slate.opening.OpenService
import so.alaz.slate.placeholder.PlaceholderQuitListener
import so.alaz.slate.placeholder.PlaceholderResolverService
import so.alaz.slate.placeholder.SlatePlaceholderHook
import so.alaz.slate.prize.PrizeEngineImpl
import so.alaz.slate.prize.StorageBackedPityTracker
import so.alaz.slate.scheduler.GlobalDispatcher
import so.alaz.slate.scheduler.ServerPlatform
import so.alaz.slate.scheduler.runOnPlayerThread
import so.alaz.slate.storage.AutomaticBackups
import so.alaz.slate.storage.ServerIdentity
import so.alaz.slate.storage.TaffyStorage
import so.alaz.slate.storage.toStorageSettings
import so.alaz.slate.util.LogUtil
import so.alaz.slate.util.createPluginScope
import so.alaz.taffy.config.ConfigLoader
import so.alaz.taffy.gui.BedrockPlayers
import so.alaz.taffy.gui.Menus
import so.alaz.taffy.gui.PromptMode
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.hooks.BedrockProvider
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.VaultOptions
import so.alaz.taffy.hooks.VaultWatch
import so.alaz.taffy.platform.EntityThread
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.RecentLog
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.SkullBuilder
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

    /** Builds player heads, with the skin lookups of [SkullBuilder.fromUuid] on [Scheduler.asyncExecutor]. */
    internal lateinit var skulls: SkullBuilder
        private set

    lateinit var configManager: ConfigManager
        private set

    /** The backups Slate takes on its own before a start or a reload upgrades the data of the server. */
    private lateinit var automaticBackups: AutomaticBackups
    lateinit var crateManager: CrateManager
        private set
    lateinit var crateWriter: CrateWriter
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

    /** Which worlds of anchors are missing on this server; null until enable builds it. */
    internal var anchorWorlds: AnchorWorlds? = null
        private set

    lateinit var displayService: DisplayService
        private set
    lateinit var guiService: GuiService
        private set

    /** Asks the editor's text and number questions, in a dialog or in chat; null until enable builds them. */
    internal var prompts: Prompts? = null
        private set
    lateinit var messages: SlateMessages
        private set
    private lateinit var vaultWatch: VaultWatch
    lateinit var claimService: ClaimService
        private set
    lateinit var playerCrateQueryService: PlayerCrateQueryService
        private set
    internal lateinit var keyGives: KeyGives
        private set

    /** Answers the `%slate_*%` placeholders from a cache, for [so.alaz.slate.placeholder.SlatePlaceholderExpansion]. */
    internal lateinit var placeholders: PlaceholderResolverService
        private set
    private lateinit var itemPluginLoads: ItemPluginLoads
    private lateinit var openingPipeline: OpeningPipeline
    private val placeholderHook = SlatePlaceholderHook()

    /** The state of every integration, for `/slate debug integrations` and the startup log. */
    lateinit var integrations: IntegrationStatuses
        private set

    /** Slate's FastStats metrics, started once per enable, for `/slate debug metrics`; null until they start. */
    var metrics: StartedMetrics? = null
        private set

    /** The recent lines of Slate's logger, for the support file of `/slate debug dump`; null until enable. */
    var recentLog: RecentLog? = null
        private set

    override fun onLoad() {
        SlateKeys.init(this)
    }

    override fun onEnable() {
        recentLog = RecentLog.attach(this)
        errorReports = ErrorReports()
        scheduler = Scheduler(this, errorReports)
        globalDispatcher = GlobalDispatcher(scheduler)
        skulls = SkullBuilder(scheduler.asyncExecutor())
        configManager = ConfigManager(this, ConfigValidator())

        LogUtil.init(logger, errorReports) { configManager.debug.isOn }
        automaticBackups = AutomaticBackups(dataFolder.toPath())
        val startUpgrade = automaticBackups.beforeConfigUpgrade({ getResource(ConfigLoader.FILE_NAME) })
        val amountUnits = try {
            CrateAmountUnits.start(dataFolder.toPath())
        } catch (failure: IOException) {
            LogUtil.error(
                "Cannot write crates/${CrateAmountUnits.FILE_NAME}, which records the conversion of crate currency " +
                    "amounts from the minor units of Slate 0.6.0, so nothing is upgraded: ${failure.message}",
            )
            server.pluginManager.disablePlugin(this)
            return
        }
        val idFile = File(dataFolder, ServerIdentity.FILE_NAME).path
        val identity = try {
            ServerIdentity.load(dataFolder.toPath()) { replaced ->
                if (replaced != null) LogUtil.warn("$idFile held no valid server id ('$replaced'), so a new one was written")
            }
        } catch (failure: IOException) {
            LogUtil.error("Cannot read or write $idFile, which holds the id of this server: ${failure.message}")
            server.pluginManager.disablePlugin(this)
            return
        }
        LogUtil.info(
            "Server id ${identity.serverId} (from $idFile): startup recovery ends only the openings and claims of this " +
                "id, so give each server that shares a database its own file",
        )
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

        val metricsSwitchedOn = configManager.current.metricsEnabled
        val metricsBuilder = SlateMetrics.builder(this, errorReports, metricsSwitchedOn)
        if (!startStorage(startUpgrade)) {
            metrics = StartedMetrics(metricsSwitchedOn, metricsBuilder.start())
            server.pluginManager.disablePlugin(this)
            return
        }
        val storageType = configManager.startup.database.type.id
        try {
            startServices(amountUnits, identity)
        } catch (failure: Throwable) {
            metrics = StartedMetrics(metricsSwitchedOn, metricsBuilder.start())
            throw failure
        }
        SlateMetrics.charts(crateManager::all, storageType, openingPipeline::completedOpenings)
            .forEach(metricsBuilder::addChart)
        metrics = StartedMetrics(metricsSwitchedOn, metricsBuilder.start())
    }

    /** Starts the services, listeners and integrations that need storage, once [startStorage] has succeeded. */
    private fun startServices(amountUnits: CrateAmountUnits, identity: ServerIdentity) {
        vaultWatch = EconomyProvider.watchVault(
            VaultOptions.of(this, errorReports, scheduler.mode() == Scheduler.Mode.FOLIA)
                .switchedOn(configManager.current.currency.vaultEnabled),
            scheduler,
        )

        itemPluginLoads = ItemPluginLoads(
            runGlobal = scheduler::global,
            recheck = { plugin -> if (this::crateManager.isInitialized) crateManager.recheckItems(plugin) else emptySet() },
            redraw = { crateIds ->
                if (this::guiService.isInitialized) {
                    guiService.refreshOpen { gui -> gui is PreviewGui && gui.crateId in crateIds }
                }
            },
            deliverQueued = ::deliverQueuedKeyGives,
        )
        detectCustomItems()
        detectRegions()
        val vaultStatus = VaultStatus(
            latest = vaultWatch::current,
            switchedOnAtEnable = configManager.current.currency.vaultEnabled,
            switchedOnInConfig = { configManager.current.currency.vaultEnabled },
        )
        integrations = IntegrationStatuses(
            economy = vaultStatus::status,
            regions = regionAccess::status,
            placeholders = placeholderHook::status,
            customItems = SlateCustomItems::statuses,
        )
        val crateCopies = Dispatchers.IO.limitedParallelism(1)
        crateManager = CrateManager(
            this,
            ConfigValidator(),
            amountUnits,
            Executor { copy -> pluginScope.launch(crateCopies) { copy.run() } },
        ) { configManager.current }
        crateEligibilityService = CrateEligibilityService(regionAccess)
        keyService = KeyServiceImpl(crateManager, storageService, scheduler)
        val prizeEngine = PrizeEngineImpl()
        val pityTracker = StorageBackedPityTracker(storageService)
        openingPipeline = OpeningPipeline(
            keyService,
            prizeEngine,
            pityTracker,
            storageService,
            scheduler,
            crateEligibilityService,
            economy = ::economy,
            crateFile = crateManager::filePath,
            serverId = identity.serverId,
        )
        openService = OpenService(crateManager, keyService, openingPipeline)
        anchorService = AnchorService(storageService)
        val worlds = AnchorWorlds(scheduler, WorldFolders(server.worldContainer.toPath(), server.levelDirectory))
        anchorWorlds = worlds
        claimService = ClaimService(storageService, crateManager, scheduler, identity)
        val recovery = OpenRecovery(storageService, scheduler, ::economy)
        val startedAt = Instant.now()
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
        crateWriter = CrateWriter(
            crates = crateManager,
            versionsFolder = dataFolder.toPath().resolve(CrateManager.VERSIONS_FOLDER),
            versionsKept = { configManager.current.backups.crateVersions },
            io = Dispatchers.IO,
            itemThread = globalDispatcher,
            beforeRead = ::backUpBeforeFileReload,
        ) {
            clearPlaceholderCache()
            displayService.reloadDisplays()
        }
        guiService = GuiService(this, scheduler, scheduler, pluginScope) { configManager.current }
        guiService.register()
        prompts = startPrompts()
        server.pluginManager.registerEvents(
            CrateInteractListener(pluginScope, keyService, openService, anchorService, scheduler) { configManager.current },
            this,
        )
        server.pluginManager.registerEvents(AnchorProtectionListener(anchorService), this)
        server.pluginManager.registerEvents(
            DisplayLifecycleListener(displayService),
            this,
        )
        server.pluginManager.registerEvents(AnchorWorldListener(anchorService, displayService, pluginScope), this)
        keyGives = KeyGives(
            scope = pluginScope,
            keyService = keyService,
            storage = storageService,
            identity = identity,
            crates = crateManager::byId,
            onlinePlayer = { id -> server.getPlayer(id) },
            onlinePlayers = { server.onlinePlayers },
            inventoryFull = { configManager.current.keys.inventoryFull },
            loading = SlateCustomItems::loading,
            buildKey = keyService::buildKeyItem,
            notify = { player, key, values -> messages.send(player, key, values) },
        )
        server.pluginManager.registerEvents(keyGives, this)
        server.pluginManager.registerEvents(
            PendingClaimOffer(pluginScope, claimService::pendingCount) { player, count ->
                messages.send(player, MessageKeys.CLAIM_PENDING_ON_JOIN, mapOf("count" to count))
            },
            this,
        )
        KeyRecipeGuard.protect(this, errorReports)

        SlateAPI.init(
            this,
            configManager,
            crateManager,
            crateWriter,
            crateEligibilityService,
            AuditedKeyService(keyService, storageService, identity.serverId),
            openService,
            storageService,
            anchorService,
            displayService,
            guiService,
            pluginScope,
            messages,
            ::economy,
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
        placeholderHook.register(this)
        if (!scheduler.global { integrations.summaries().forEach(LogUtil::info) }) {
            LogUtil.warn("The integration states are not logged on the first tick")
        }
        // Recovery runs on the first tick, once every plugin has enabled and registered its economy with Vault.
        val recovers = scheduler.global {
            pluginScope.launch { recovery.recover(startedAt, identity) }
        }
        if (!recovers) {
            LogUtil.warn("The unfinished openings were not recovered; the next startup recovers them")
        }
        // The worlds of the anchors are checked on the first tick, once the plugins that load worlds have enabled.
        if (!scheduler.global { logMissingAnchorWorlds(worlds) }) {
            LogUtil.debug("The worlds of the crate anchors were not checked on the first tick")
        }
    }

    /**
     * Builds the prompts the editor asks through, in [PromptMode.DIALOG], over Taffy's menu parts with no menus: the
     * messages of the locale files, the entity tasks of [scheduler], an [EntityThread] over it and [errorReports].
     * Bedrock players, found through Floodgate and then Geyser by [BedrockProvider.detect], answer in chat, and so does
     * every player on a server without a usable Dialog API, which the prompts log one warning about. Call while Slate
     * is enabled, on the server thread.
     */
    private fun startPrompts(): Prompts {
        val bedrock = BedrockProvider.detect(this, errorReports, true).provider()
        val parts = Menus.Parts.of(
            this,
            messages.textSource(),
            { player, task -> scheduler.entity(player, task) },
            EntityThread.on(scheduler, server),
            errorReports,
        )
        val players = if (bedrock == null) BedrockPlayers.NONE else BedrockPlayers(bedrock::bedrock)
        return Prompts(parts, PromptMode.DIALOG, players) { task, delay -> scheduler.delayedAsync(task, delay) }
    }

    /**
     * Reads the stored anchors in [pluginScope] and logs the line of [AnchorWorlds.logMissing] for them. A failure is
     * logged and reported.
     */
    private fun logMissingAnchorWorlds(worlds: AnchorWorlds) {
        pluginScope.launch {
            try {
                worlds.logMissing(anchorService.allAnchors())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                LogUtil.error("anchor.worlds", "Could not check the worlds of the crate anchors", failure)
            }
        }
    }

    /**
     * The Vault economy crate costs and currency prizes move money through, as the [VaultWatch] found it last, or null
     * when none is registered with Vault, `currency.vault.enabled` is false or Slate has not enabled. May be called
     * from any thread.
     */
    fun economy(): EconomyProvider? = if (this::vaultWatch.isInitialized) vaultWatch.current().provider() else null

    /** Disables every part [onEnable] built, through [shutDownSlate]. */
    override fun onDisable() {
        recentLog?.close()
        if (!this::errorReports.isInitialized) return
        if (this::vaultWatch.isInitialized) vaultWatch.close()
        shutDownSlate(
            logger = logger,
            errors = errorReports,
            unregisterPlaceholders = placeholderHook::unregister,
            clearPlaceholders = { if (this::placeholders.isInitialized) placeholders.clear() },
            prompts = prompts,
            guiService = if (this::guiService.isInitialized) guiService else null,
            displayService = if (this::displayService.isInitialized) displayService else null,
            scheduler = if (this::scheduler.isInitialized) scheduler else null,
            openingPipeline = if (this::openingPipeline.isInitialized) openingPipeline else null,
            claimService = if (this::claimService.isInitialized) claimService else null,
            keyGives = if (this::keyGives.isInitialized) keyGives else null,
            closeCustomItems = SlateCustomItems::close,
            storageService = if (this::storageService.isInitialized) storageService else null,
            scope = supervisorJob,
            metrics = metrics?.metrics,
        )
        LogUtil.flushRepeats()
    }

    /**
     * Detects the custom item plugins through [SlateCustomItems.detect]. Once a plugin loads or reloads its items,
     * [ItemPluginLoads.itemsLoaded] checks the crate items again, redraws the open previews of the crates that use it
     * and delivers the queued physical key gives of the online players on the global region thread. Crate anchor displays are built from the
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

    /** Delivers the queued physical key gives of every online player, through [KeyGives.deliverOnline]. */
    internal fun deliverQueuedKeyGives() {
        if (this::keyGives.isInitialized) keyGives.deliverOnline()
    }

    /**
     * Starts [storageService] from the database config, waiting on the server thread up to [STORAGE_START_TIMEOUT].
     * Returns false, with the reason logged, when the config does not give valid settings or storage does not start.
     * A timeout and a failure [TaffyStorage.isDatabaseFailure] accepts are logged on one line and not reported; that
     * line of a failure holds the lines of [TaffyStorage.diagnostics].
     *
     * On SQLite the start keeps the newest `backups.automatic-copies` copies Taffy takes before an upgrade of the
     * layout. Before storage starts, [AutomaticBackups.beforeStart] logs its line on MySQL, MariaDB and PostgreSQL.
     * Once storage runs, [backUpAfterStart] runs with [startUpgrade] and the copy this start took.
     */
    private fun startStorage(startUpgrade: AutomaticBackups.Upgrade?): Boolean {
        val settings = try {
            configManager.startup.database.toStorageSettings(configManager.startup.backups.automaticCopies)
        } catch (invalid: IllegalArgumentException) {
            LogUtil.error("Cannot start the database: ${invalid.message}")
            return false
        }
        storageService = TaffyStorage(this, errorReports, settings)
        automaticBackups.beforeStart(storageService)
        val layoutCopies = automaticBackups.layoutCopies()
        val started = try {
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
        if (started) backUpAfterStart(startUpgrade, automaticBackups.layoutCopySince(layoutCopies))
        return started
    }

    /**
     * Runs [AutomaticBackups.afterStart] on the started [storageService] in [pluginScope], waiting on the server
     * thread up to [BACKUP_TIMEOUT]. A copy still running then goes on while the start goes on, and its lines are
     * logged once it ends. A failure is logged with its stack trace and reported, and the start goes on.
     */
    private fun backUpAfterStart(startUpgrade: AutomaticBackups.Upgrade?, layoutCopy: Path?) {
        val backups = pluginScope.launch {
            try {
                automaticBackups.afterStart(storageService, startUpgrade, layoutCopy)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                LogUtil.error("storage", "Could not take the automatic backups after the database started", failure)
            }
        }
        val ended = runBlocking { withTimeoutOrNull(BACKUP_TIMEOUT) { backups.join() } } != null
        if (!ended) {
            LogUtil.warn(
                "The copy of the database before the config upgrade did not end within ${BACKUP_TIMEOUT.inWholeSeconds} " +
                    "seconds, so Slate starts while it goes on; the console names the copy and the command that " +
                    "restores it once it is written",
            )
        }
    }

    /**
     * Takes the copies of [AutomaticBackups.beforeReload] before a reload reads `config.yml` and the crate files, with
     * the settings in effect. Call off the server threads, before the reload. Nothing before [startStorage] has run. A
     * failure is logged with its stack trace and reported, and the reload goes on.
     */
    internal suspend fun backUpBeforeReload() {
        if (!this::automaticBackups.isInitialized || !this::storageService.isInitialized) return
        try {
            automaticBackups.beforeReload(storageService, { getResource(ConfigLoader.FILE_NAME) }, configManager.current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("storage", "Could not take the automatic backups before the reload", failure)
        }
    }

    /**
     * Takes the copies of [AutomaticBackups.beforeFileReload] before [CrateWriter.reload] reads the crate [files]
     * again, with the settings in effect. A failure is logged with its stack trace and reported, and the reload goes
     * on.
     */
    private suspend fun backUpBeforeFileReload(files: Collection<File>) {
        try {
            automaticBackups.beforeFileReload(storageService, files.map(File::toPath), configManager.current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LogUtil.error("storage", "Could not take the automatic backups before the crate files were read again", failure)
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

    private companion object {
        val STORAGE_START_TIMEOUT = 30.seconds
        val BACKUP_TIMEOUT = 60.seconds
        val ONE_TICK: java.time.Duration = java.time.Duration.ofMillis(50)
    }
}
