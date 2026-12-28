package so.alaz.slate.gui.editor

import io.mockk.clearAllMocks
import io.mockk.clearConstructorMockk
import io.mockk.clearMocks
import io.mockk.clearStaticMockk
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Function
import java.util.function.Supplier
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.UnsafeValues
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.GuiConfig
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.mockCrateWrites
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.gui.MenuTesting
import so.alaz.taffy.gui.Menus
import so.alaz.taffy.gui.Prompts
import so.alaz.taffy.platform.EntityThread
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.Scheduler
import so.alaz.taffy.platform.Text
import so.alaz.taffy.platform.ThreadTag

/**
 * The crate file [text] as `crates/alpha.yml` of a data folder of its own, the crate manager and crate writer of Slate
 * over that folder, and a [GuiService] whose inventories are mocks. A test opens an editor, clicks its tiles as the
 * server delivers a click, and answers their asks in chat through the chat prompts of [MenuTesting] over the bundled
 * `en.yml`, and [changes] compares the crate the written file is parsed back to with the crate before the edit.
 *
 * Items are built as relaxed mocks whose meta is never edited, since an item's meta needs a running server. The item
 * the player holds is [hand], read through a scheduler that runs each task at once, and a serialized item decodes to
 * the stack [decoded] gives for its bytes.
 */
internal class EditorRoundTrip(text: String) : AutoCloseable {
    private val dataFolder: Path = Files.createTempDirectory("slate-editor-round-trip")
    private val reparseFolder: Path = Files.createTempDirectory("slate-editor-round-trip-reparse")
    val crateFile: Path = dataFolder.resolve("crates").resolve("$ID.yml")

    private val logger = Logger.getAnonymousLogger()
    private val plain = PlainTextComponentSerializer.plainText()
    private val sent = CopyOnWriteArrayList<Component>()
    private val timers = CopyOnWriteArrayList<Runnable>()
    private val playerId = UUID.randomUUID()

    /** Every error a click logged instead of throwing. */
    private val failures = CopyOnWriteArrayList<Throwable>()

    /** How many times the player heard that a click was denied. */
    @Volatile
    var denials = 0
        private set

    /** The inventory the player sees, or null on their own screen, as while an ask waits. */
    @Volatile
    private var showing: Inventory? = null

    /** The item in the player's main hand, an empty one until a test puts another there. */
    @Volatile
    var hand: ItemStack = emptyItem()

    /** Every item a menu builds, which records no meta. */
    private val stack = mockk<ItemStack>(relaxed = true).also { every { it.clone() } returns it }

    /** The stack each serialized item decodes to, by its bytes. */
    val decoded = mutableMapOf<List<Byte>, ItemStack>()

    private val player = mockk<Player>(relaxed = true) {
        every { uniqueId } returns playerId
        every { name } returns "Steve"
        every { locale() } returns Locale.ENGLISH
        every { isOnline } returns true
        every { isDead } returns false
        every { sendMessage(any<Component>()) } answers { sent += firstArg<Component>() }
        every { inventory.itemInMainHand } answers { hand }
        every { openInventory(any<Inventory>()) } answers {
            showing = firstArg()
            mockk<InventoryView>(relaxed = true)
        }
        every { closeInventory(any<InventoryCloseEvent.Reason>()) } answers { close(firstArg()) }
        every { closeInventory() } answers { close(InventoryCloseEvent.Reason.PLUGIN) }
    }
    private val menuPlugin = mockk<Plugin>(relaxed = true) {
        every { name } returns "Slate"
        every { logger } returns this@EditorRoundTrip.logger
    }
    private val entity = object : EntityThread {
        override fun <T> call(player: UUID, task: Function<Player, T>): CompletableFuture<T> =
            try {
                CompletableFuture.completedFuture(task.apply(this@EditorRoundTrip.player))
            } catch (failure: RuntimeException) {
                CompletableFuture.failedFuture(failure)
            }
    }
    private val messages: SlateMessages = SlateMessages.load(
        dataFolder,
        { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
        logger,
        Text(logger),
        { PluginConfig() },
    ) { _, task -> task() }
    private val testing = MenuTesting(
        Menus.Parts.of(menuPlugin, messages.textSource(), { _, task -> task.run() }, entity, ErrorReports()),
    )
    private val prompts: Prompts = testing.prompts { task, _ -> timers += task }
    private val plugin = mockk<SlatePlugin> {
        every { dataFolder } returns this@EditorRoundTrip.dataFolder.toFile()
        every { logger } returns this@EditorRoundTrip.logger
        every { prompts } returns this@EditorRoundTrip.prompts
    }
    private val service = GuiService(
        menuPlugin,
        mockk(relaxed = true),
        FakeDispatcher(),
        CoroutineScope(Dispatchers.Unconfined),
        ownScreen = { showing == null },
        pluginConfigProvider = { PluginConfig(gui = GuiConfig(clickCooldownMs = 0)) },
    )
    private val scheduler = mockk<Scheduler> {
        val dispatcher = FakeDispatcher()
        every { dispatch<Any?>(any(), any()) } answers {
            dispatcher.dispatch(firstArg<ThreadTag>(), secondArg<Supplier<Any?>>())
        }
    }
    private val unsafe = mockk<UnsafeValues> {
        every { deserializeItem(any()) } answers {
            val bytes = firstArg<ByteArray>().toList()
            decoded[bytes] ?: throw IllegalArgumentException("no item is serialized as $bytes")
        }
    }
    val manager: CrateManager

    init {
        Files.createDirectories(crateFile.parent)
        Files.writeString(crateFile, text)
        manager = CrateManager(plugin, ConfigValidator()) { PluginConfig() }

        mockkObject(SlateAPI, GuiSounds, KeyEditorPreviewResolver, LogUtil)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.configManager() } returns null
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.scheduler() } returns scheduler
        every { SlateAPI.guiService() } returns service
        every { SlateAPI.crateManager() } returns manager
        mockCrateWrites(manager, dataFolder)
        every { GuiSounds.click(any()) } returns Unit
        every { GuiSounds.navigate(any()) } returns Unit
        every { GuiSounds.pageTurn(any()) } returns Unit
        every { GuiSounds.success(any()) } returns Unit
        every { GuiSounds.denied(any()) } answers { denials++ }
        every { LogUtil.error(any<String>(), any<String>(), any<Throwable>()) } answers { failures += thirdArg<Throwable>() }
        coEvery { KeyEditorPreviewResolver.buildPreview(any(), any()) } returns stack

        mockkStatic(Bukkit::class, ItemStack::class)
        every { Bukkit.getPlayer(playerId) } returns player
        every { Bukkit.getUnsafe() } returns unsafe
        every { Bukkit.isOwnedByCurrentRegion(any<Entity>()) } returns true
        every { Bukkit.createInventory(any(), any<Int>(), any<Component>()) } answers {
            inventory(firstArg(), secondArg())
        }
        every { ItemStack.of(any<Material>(), any<Int>()) } returns stack
        every { ItemStack.of(any<Material>()) } returns stack
        mockkConstructor(ItemStack::class)
        every { anyConstructed<ItemStack>().editMeta(any()) } returns true
        every { anyConstructed<ItemStack>().clone() } returns stack

        manager.load()
        assertNotNull(manager.byId(ID), "the crate file of the test does not load")
    }

    override fun close() {
        prompts.shutdown()
        unmockkConstructor(ItemStack::class)
        unmockkStatic(Bukkit::class, ItemStack::class)
        unmockkObject(SlateAPI, GuiSounds, KeyEditorPreviewResolver, LogUtil)
        dataFolder.toFile().deleteRecursively()
        reparseFolder.toFile().deleteRecursively()
        // MockK keeps the mocks of an ended test reachable with every call they recorded.
        clearAllMocks(answers = false, recordedCalls = true, childMocks = false)
    }

    /** The crate in effect. */
    fun crate(): CrateDefinition = requireNotNull(manager.byId(ID)) { "the crate is not in effect" }

    /** The crate a crate manager of its own parses the crate file to, as Slate starting with the file would. */
    fun reparsed(): CrateDefinition {
        val crates = reparseFolder.resolve("crates")
        reparseFolder.toFile().deleteRecursively()
        Files.createDirectories(crates)
        Files.copy(crateFile, crates.resolve("$ID.yml"))
        val fresh = mockk<SlatePlugin> {
            every { dataFolder } returns reparseFolder.toFile()
            every { logger } returns this@EditorRoundTrip.logger
        }
        val parser = CrateManager(fresh, ConfigValidator()) { PluginConfig() }
        parser.load()
        return requireNotNull(parser.byId(ID)) { "the crate file does not load: ${Files.readString(crateFile)}" }
    }

    /** Opens [gui] for the player. */
    fun open(gui: SlateGui) = runBlocking { service.openGui(player, gui) }

    /** The menu of Slate the player sees. */
    fun menu(): SlateGui {
        checkNotNull(showing) { "the player sees no menu" }
        val sessions = GuiService::class.java.getDeclaredField("sessionsByPlayer")
            .apply { isAccessible = true }
            .get(service) as Map<*, *>
        return requireNotNull(sessions[playerId] as? GuiSession) { "the player has no menu of Slate open" }.gui
    }

    /** Clicks [slot] of the menu the player sees with [type], as the server delivers a click. */
    fun click(slot: Int, type: ClickType = ClickType.LEFT) {
        forget()
        val top = checkNotNull(showing) { "the player sees no menu" }
        val view = mockk<InventoryView>(relaxed = true) { every { topInventory } returns top }
        val event = mockk<InventoryClickEvent>(relaxed = true) {
            every { this@mockk.view } returns view
            every { whoClicked } returns player
            every { rawSlot } returns slot
            every { click } returns type
        }
        service.onInventoryClick(event)
        assertTrue(failures.isEmpty(), "the click on slot $slot failed: $failures")
    }

    /** Clicks [slot], which asks, and answers the ask with [answer], which the ask takes. */
    fun ask(slot: Int, answer: String) {
        click(slot)
        answer(answer)
    }

    /** Answers the waiting ask with [text] and checks that the ask took it, which opens the menu again. */
    fun answer(text: String) {
        assertNull(showing, "an ask waits for '$text'")
        val before = sent.size
        assertTrue(testing.chat(player, text), "an ask takes '$text'")
        assertNotNull(showing, "the ask refused '$text': ${said(before)}")
        assertTrue(failures.isEmpty(), "the answer '$text' failed: $failures")
    }

    /**
     * Clicks [slot], which asks, answers the ask with [text], checks that the ask refused it and kept waiting, and
     * cancels the ask. Gives the text of what the player was told of the refusal.
     */
    fun refuse(slot: Int, text: String): List<String> {
        click(slot)
        assertNull(showing, "an ask waits for '$text'")
        val before = sent.size
        assertTrue(testing.chat(player, text), "an ask takes '$text'")
        assertNull(showing, "the ask took '$text'")
        val reason = said(before)
        assertTrue(reason.isNotEmpty(), "the player is told why '$text' is refused")
        assertTrue(testing.chat(player, "cancel"))
        assertNotNull(showing, "the cancelled ask opens the menu again")
        return reason
    }

    /** The text of each message the player was sent after the first [from]. */
    fun said(from: Int = 0): List<String> = sent.drop(from).map(plain::serialize)

    /** How many messages the player was sent. */
    fun sentCount(): Int = sent.size

    /** An empty item, as the main hand of a player who holds nothing gives. */
    fun emptyItem(): ItemStack = mockk<ItemStack>(relaxed = true).also {
        every { it.isEmpty } returns true
        every { it.clone() } returns it
    }

    /** Runs [action] and checks that the player was told [text]. */
    fun told(text: String, action: () -> Unit) {
        val from = sent.size
        action()
        assertTrue(said(from).any { text in it }, "the player is told '$text': ${said(from)}")
    }

    /**
     * Runs [edit], checks that it wrote the crate file, and that the file is parsed back to what [expected] gives for
     * the crate parsed before the edit, and is the file of the crate in effect.
     */
    fun changes(expected: (CrateDefinition) -> CrateDefinition, edit: () -> Unit) {
        val before = reparsed()
        val bytes = Files.readAllBytes(crateFile)
        val told = sent.size
        edit()
        assertFalse(bytes.contentEquals(Files.readAllBytes(crateFile)), "the edit wrote nothing: ${said(told)}")
        val after = reparsed()
        assertEquals(expected(before).copy(contentHash = after.contentHash), after)
        assertEquals(after, crate(), "the crate in effect is the one the file is parsed to")
    }

    /** Runs [edit] and checks that it left the crate file as it was. */
    fun unchanged(edit: () -> Unit) {
        val bytes = Files.readAllBytes(crateFile)
        edit()
        assertArrayEquals(bytes, Files.readAllBytes(crateFile), "the edit wrote the crate file")
    }

    /**
     * An inventory of [size] slots held by [owner] that keeps no item: its methods give [owner], [size], and otherwise
     * nothing, false or zero.
     */
    private fun inventory(owner: InventoryHolder, size: Int): Inventory =
        Proxy.newProxyInstance(Inventory::class.java.classLoader, arrayOf(Inventory::class.java)) { proxy, method, args ->
            when (method.name) {
                "getHolder" -> owner
                "getSize" -> size
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "inventory of $size slots"
                else -> when (method.returnType) {
                    java.lang.Boolean.TYPE -> false
                    Integer.TYPE -> 0
                    else -> null
                }
            }
        } as Inventory

    /**
     * Drops the calls the mocks recorded, which no test verifies and which would otherwise add up with every menu
     * drawn.
     */
    private fun forget() {
        clearMocks(stack, player, answers = false, recordedCalls = true, childMocks = false)
        clearMocks(SlateAPI, GuiSounds, KeyEditorPreviewResolver, LogUtil, answers = false, recordedCalls = true, childMocks = false)
        clearConstructorMockk(ItemStack::class, answers = false, recordedCalls = true, childMocks = false)
        clearStaticMockk(Bukkit::class, ItemStack::class, answers = false, recordedCalls = true, childMocks = false)
    }

    /** Closes the inventory the player sees, as the server does, and tells the menus. */
    private fun close(reason: InventoryCloseEvent.Reason) {
        val top = showing ?: return
        showing = null
        val event = mockk<InventoryCloseEvent>(relaxed = true) {
            every { inventory } returns top
            every { this@mockk.player } returns this@EditorRoundTrip.player
            every { this@mockk.reason } returns reason
        }
        service.onInventoryClose(event)
    }

    companion object {
        const val ID = "alpha"
    }
}

/** A crate of a round trip: weighted or percent, with or without a reward that gives a currency grant. */
enum class RoundTripCrate(val percent: Boolean, val grants: Boolean) {
    WEIGHTED(percent = false, grants = false),
    WEIGHTED_WITH_GRANTS(percent = false, grants = true),
    PERCENT(percent = true, grants = false),
    PERCENT_WITH_GRANTS(percent = true, grants = true),
    ;

    /**
     * The crate file of the crate: one currency cost, and the rewards `gem`, `rock` and `dust`, and with [grants]
     * `coins`, which gives a currency grant and runs a command. Each reward has a weight, or in percent mode a
     * chance, the chances totalling 100. With [tiered] the crate is tiered: `gem` and `rock` are in tier `common` and
     * the others in tier `rare`. [allowEmpty] sets `selection.allow-empty`, and in percent mode takes 10 off the chance
     * of `gem`, which leaves a chance of no reward. With [pity] the crate guarantees a reward of tier `rare` every 10
     * openings.
     */
    fun yaml(tiered: Boolean = false, allowEmpty: Boolean = false, pity: Boolean = false): String {
        require(!tiered || !percent) { "a tiered crate is weighted" }
        require(!pity || tiered) { "a crate with pity is tiered" }
        fun odds(weight: Int, chance: Int) = if (percent) "chance: $chance" else "weight: $weight"
        fun tier(id: String) = if (tiered) "\n    tier: $id" else ""
        val selection = buildString {
            append("selection:\n  mode: ${if (percent) "percent" else "weighted"}\n")
            if (tiered) append("  structure: tiers\n")
            if (allowEmpty) append("  allow-empty: true\n")
        }
        val tiers = if (!tiered) "" else """
            |tiers:
            |  common:
            |    name: Common
            |    weight: 3
            |  rare:
            |    name: "<blue>Rare</blue>"
            |    weight: 1
            |
        """.trimMargin()
        val guarantee = if (!pity) "" else """
            |pity:
            |  enabled: true
            |  opens-required: 10
            |  guaranteed-tier: rare
            |
        """.trimMargin()
        val coins = if (!grants) "" else """
            |  coins:
            |    name: "<gold>Coins</gold>"
            |    ${odds(2, 10)}${tier("rare")}
            |    commands:
            |      - say coins
            |    grants:
            |      - type: currency
            |        provider: vault
            |        amount: 250.50
            |
        """.trimMargin()
        return """
            |config-version: 2
            |name: Alpha
            |required-keys: 1
            |max-pulls: -1
            |cooldown: 0s
            |allowed-worlds:
            |  - world
            |costs:
            |  - type: currency
            |    amount: 5
            |key:
            |  name: "<yellow>Alpha Key</yellow>"
            |  material: TRIPWIRE_HOOK
            |animation:
            |  enabled: false
            |  template: csgo
            |
        """.trimMargin() + selection + tiers + guarantee + """
            |prizes:
            |  gem:
            |    name: "<aqua>Gem</aqua>"
            |    ${odds(3, (if (grants) 40 else 50) - (if (allowEmpty) 10 else 0))}${tier("common")}
            |    items:
            |      - DIAMOND
            |  rock:
            |    name: Rock
            |    ${odds(2, 30)}${tier("common")}
            |    items:
            |      - STONE
            |    commands:
            |      - say rock
            |    messages:
            |      - "<gray>Rock</gray>"
            |  dust:
            |    name: Dust
            |    ${odds(1, 20)}${tier("rare")}
            |    items:
            |      - GLOWSTONE_DUST
            |
        """.trimMargin() + coins
    }
}
