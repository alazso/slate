package so.alaz.slate.api

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import org.bukkit.inventory.ItemStack
import so.alaz.slate.SlatePlugin
import so.alaz.slate.config.ConfigManager
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateWriter
import so.alaz.slate.display.DisplayService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.key.KeyService
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.OpenService
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.PlayerCrateQueryService
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.platform.Scheduler

object SlateAPI {
    private var plugin: SlatePlugin? = null
    private var configManager: ConfigManager? = null
    private var crateManager: CrateManager? = null
    private var crateWriter: CrateWriter? = null
    private var crateEligibilityService: CrateEligibilityService? = null
    private var keyService: KeyService? = null
    private var openService: OpenService? = null
    private var storageService: StorageService? = null
    private var anchorService: AnchorService? = null
    private var displayService: DisplayService? = null
    private var guiService: GuiService? = null
    private var pluginScope: CoroutineScope? = null
    private var messages: SlateMessages? = null
    private var currentEconomy: () -> EconomyProvider? = { null }
    private var claimService: ClaimService? = null
    private var playerCrateQueryService: PlayerCrateQueryService? = null

    fun init(
        plugin: SlatePlugin,
        configManager: ConfigManager,
        crateManager: CrateManager,
        crateWriter: CrateWriter,
        crateEligibilityService: CrateEligibilityService,
        keyService: KeyService,
        openService: OpenService,
        storageService: StorageService,
        anchorService: AnchorService,
        displayService: DisplayService,
        guiService: GuiService,
        pluginScope: CoroutineScope,
        messages: SlateMessages,
        economy: () -> EconomyProvider?,
        claimService: ClaimService,
        playerCrateQueryService: PlayerCrateQueryService,
    ) {
        this.plugin = plugin
        this.configManager = configManager
        this.crateManager = crateManager
        this.crateWriter = crateWriter
        this.crateEligibilityService = crateEligibilityService
        this.keyService = keyService
        this.openService = openService
        this.storageService = storageService
        this.anchorService = anchorService
        this.displayService = displayService
        this.guiService = guiService
        this.pluginScope = pluginScope
        this.messages = messages
        this.currentEconomy = economy
        this.claimService = claimService
        this.playerCrateQueryService = playerCrateQueryService
    }

    fun isKey(item: ItemStack): Boolean = requireReady(keyService).isKey(item)
    fun getCrateForKey(item: ItemStack): CrateDefinition? = requireReady(keyService).getCrateForKey(item)
    suspend fun getVirtualKeys(uuid: UUID, crateId: String): Int = requireReady(keyService).getVirtualKeys(uuid, crateId)

    fun configManager(): ConfigManager? = configManager
    fun crateManager(): CrateManager? = crateManager

    /** The writer every change Slate makes to a crate file goes through. */
    fun crateWriter(): CrateWriter? = crateWriter
    fun crateEligibilityService(): CrateEligibilityService? = crateEligibilityService
    fun keyService(): KeyService? = keyService
    fun openService(): OpenService? = openService
    fun storageService(): StorageService? = storageService
    fun anchorService(): AnchorService? = anchorService
    fun displayService(): DisplayService? = displayService
    fun guiService(): GuiService? = guiService
    fun pluginScope(): CoroutineScope? = pluginScope
    fun plugin(): SlatePlugin? = plugin
    fun messages(): SlateMessages? = messages

    /**
     * The Vault economy crate costs and currency prizes move money through, as Slate found it last, or null when none
     * is registered with Vault or `currency.vault.enabled` is false. Its calls run on the thread
     * [EconomyProvider.thread] names. The provider is the copy of Taffy bundled in Slate, relocated under
     * `so.alaz.slate.libs.taffy`.
     */
    fun economy(): EconomyProvider? = currentEconomy()
    fun claimService(): ClaimService? = claimService
    fun playerCrateQueryService(): PlayerCrateQueryService? = playerCrateQueryService
    fun scheduler(): Scheduler? = plugin?.scheduler

    private fun <T> requireReady(value: T?): T =
        value ?: throw IllegalStateException("Slate not enabled")
}
