package so.alaz.slate.opening

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import net.kyori.adventure.text.Component
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.PrizeGrant
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.animation.AnimationGui
import so.alaz.slate.gui.animation.AnimationItemFactory
import so.alaz.slate.gui.animation.PrizeDisplay
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.slate.prize.PrizeEngine
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler

/**
 * An opening animation whose frame throws, in each template: the animation ends at its first error with one warning
 * naming the crate, the template and the prize, one report, and its last frame shown, and the opening delivers the
 * prize with a complete receipt. A display item that cannot be built ends the animation before it starts. The live
 * server check is not covered here.
 */
class AnimationErrorTest {
    private lateinit var player: Player
    private lateinit var inventory: PlayerInventory
    private lateinit var slots: InventorySlots
    private lateinit var animationInventory: Inventory
    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val warnings = CopyOnWriteArrayList<LogRecord>()
    private val placed = CopyOnWriteArrayList<Pair<Int, ItemStack?>>()
    private val animations = CopyOnWriteArrayList<RunningAnimation>()
    private val prizeStack = mockk<ItemStack>(relaxed = true)
    private val decoyStack = mockk<ItemStack>(relaxed = true)

    @BeforeEach
    fun setup() {
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    if (record.level.intValue() >= Level.WARNING.intValue()) warnings += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, reports)
        mockkStatic(Bukkit::class)
        mockkObject(ItemUtil)
        FakeItemCodec.install()
        mockkObject(AnimationItemFactory)
        every { AnimationItemFactory.fromPrize(any()) } answers {
            if (firstArg<Prize>().id == WON) prizeStack else decoyStack
        }
        every { ItemUtil.expandPrizeItem(any(), any()) } answers { listOf(InventorySlots.stack(Material.DIAMOND, 1)) }

        inventory = mockk(relaxed = true)
        slots = InventorySlots(STORAGE_SLOTS)
        slots.install(inventory)
        player = onlinePlayer(UUID.randomUUID())

        val pluginManager = mockk<PluginManager>(relaxed = true)
        val server = mockk<Server>(relaxed = true)
        every { Bukkit.getPluginManager() } returns pluginManager
        every { Bukkit.getServer() } returns server
        every { server.pluginManager } returns pluginManager
        every { Bukkit.getConsoleSender() } returns mockk<ConsoleCommandSender>(relaxed = true)
        every { Bukkit.dispatchCommand(any(), any()) } returns true

        animationInventory = mockk(relaxed = true)
        val holder = slot<InventoryHolder>()
        every { Bukkit.createInventory(capture(holder), any<Int>(), any<Component>()) } returns animationInventory
        every { animationInventory.holder } answers { holder.captured }
        every { animationInventory.setItem(any(), any()) } answers { placed += firstArg<Int>() to secondArg<ItemStack?>() }
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @ParameterizedTest
    @ValueSource(strings = ["csgo", "slot-machine", "agency-pick"])
    fun `a frame that throws ends the animation at once with one warning, its last frame and the prize delivered`(
        template: String,
    ) = runTest {
        val crate = animatedCrate(template)
        val prize = crate.prizes.first()
        val seeded = IllegalStateException("seeded frame error")
        val armed = AtomicBoolean(false)
        val display = PrizeDisplay.build(prize, crate.prizes.drop(1))
        val throwing = PrizeDisplay { shown ->
            if (armed.compareAndSet(true, false)) throw seeded
            display.of(shown)
        }
        val gui = guiService { _, _ -> throwing }
        val (openService, receipts, economy) = openingHarness(crate, gui)

        val opening = async { openService.openFromInteraction(player, crate, null) }
        testScheduler.runCurrent()
        val animation = animations.single()
        repeat(FRAMES_BEFORE_ERROR) { animation.step.run() }
        assertFalse(opening.isCompleted)
        placed.clear()
        armed.set(true)
        repeat(ANIMATION_TICKS) { animation.step.run() }
        testScheduler.runCurrent()

        assertEquals(OpeningResult.Success(prize.id), opening.await())
        assertFalse(armed.get(), "the seeded frame threw")
        verify(exactly = 1) { animation.handle.cancel() }
        val lastFrame = gui.templateFor(crate.animation!!).frame(ANIMATION_TICKS, prize, crate.prizes.drop(1), display)
        assertEquals(lastFrame.slotItems.toList(), placed.toList())
        assertSame(prizeStack, placed.toMap()[13])

        val warning = warnings.single()
        assertEquals(Level.WARNING, warning.level)
        assertSame(seeded, warning.thrown)
        listOf("'${crate.id}'", "'$template'", "'${prize.id}'").forEach {
            assertTrue(warning.message.contains(it), "${warning.message} names $it")
        }
        assertEquals(listOf(AnimationGui.TICK_ERROR_SOURCE to seeded), reported.map { it.first to it.second })

        assertDelivered(prize, receipts.values.single(), economy)
    }

    @ParameterizedTest
    @ValueSource(strings = ["csgo", "slot-machine", "agency-pick"])
    fun `a display item that cannot be built skips the animation with one warning and delivers the prize`(
        template: String,
    ) = runTest {
        val crate = animatedCrate(template)
        val prize = crate.prizes.first()
        val broken = IllegalStateException("bad custom item")
        every { AnimationItemFactory.fromPrize(match { it.id == DECOY }) } throws broken
        val gui = guiService(PrizeDisplay::build)
        val (openService, receipts, economy) = openingHarness(crate, gui)

        val opening = async { openService.openFromInteraction(player, crate, null) }
        testScheduler.runCurrent()

        assertEquals(OpeningResult.Success(prize.id), opening.await())
        assertEquals(emptyList<RunningAnimation>(), animations.toList())
        verify(exactly = 0) { Bukkit.createInventory(any(), any<Int>(), any<Component>()) }
        val warning = warnings.single()
        assertSame(broken, warning.thrown)
        listOf("'${crate.id}'", "'$template'", "'${prize.id}'").forEach {
            assertTrue(warning.message.contains(it), "${warning.message} names $it")
        }
        assertEquals(listOf(GuiService.ITEMS_ERROR_SOURCE to broken), reported.map { it.first to it.second })

        assertDelivered(prize, receipts.values.single(), economy)
    }

    private fun assertDelivered(prize: Prize, receipt: OpenOperation, economy: FakeVaultEconomy) {
        assertEquals(mapOf(Material.DIAMOND to 1), slots.given)
        assertEquals(listOf(BigDecimal("500")), economy.deposits)
        verify(exactly = 1) { Bukkit.dispatchCommand(any(), "reward Alex") }
        assertEquals(OpenOperationState.DELIVERED, receipt.state)
        assertEquals(prize.id, receipt.prizeId)
        assertEquals(
            listOf(DeliveryStep.ITEM, DeliveryStep.CURRENCY_GRANT, DeliveryStep.MESSAGES, DeliveryStep.COMMAND),
            receipt.deliverySteps.map { it.type },
        )
        assertTrue(
            receipt.deliverySteps.all { it.status == DeliveryStepStatus.CONFIRMED },
            "every delivery step is confirmed: ${receipt.deliverySteps}",
        )
    }

    private fun TestScope.guiService(prizeDisplay: (Prize, List<Prize>) -> PrizeDisplay): GuiService = GuiService(
        mockk(relaxed = true),
        scheduler(),
        SplitDispatcher(),
        this,
        pluginConfigProvider = { PluginConfig() },
        prizeDisplay = prizeDisplay,
    )

    /** The open service of [crate] playing its animation through [gui], the receipts it writes, and its economy. */
    private fun openingHarness(
        crate: CrateDefinition,
        gui: GuiService,
    ): Triple<OpenService, Map<String, OpenOperation>, FakeVaultEconomy> {
        val prize = crate.prizes.first()
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        val storage = mockk<StorageService>(relaxed = true)
        val receipts = stubReceipts(storage)
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        val keyService = mockk<KeyService>()
        coEvery { keyService.countKeys(any(), crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(any(), crate, KeyType.Virtual) } returns true
        val prizeEngine = mockk<PrizeEngine>()
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        val pipeline = OpeningPipeline(
            keyService,
            prizeEngine,
            mockk(),
            storage,
            dispatcher,
            CrateEligibilityService(),
            economy = { economy },
            animator = { gui },
        )
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        return Triple(OpenService(crateManager, keyService, pipeline), receipts, economy)
    }

    /** A scheduler whose repeating entity tasks only run when the test runs their step, recorded in [animations]. */
    private fun scheduler(): Scheduler {
        val scheduler = mockk<Scheduler>()
        every { scheduler.repeatingEntity(any(), any(), any(), any(), any()) } answers {
            var cancelled = false
            val handle = mockk<ScheduledTask>()
            every { handle.isCancelled } answers { cancelled }
            every { handle.cancel() } answers {
                cancelled = true
                ScheduledTask.CancelledState.CANCELLED_BY_CALLER
            }
            val step = secondArg<Runnable>()
            animations += RunningAnimation(Runnable { if (!cancelled) step.run() }, handle)
            handle
        }
        every { scheduler.entity(any(), any()) } returns Unit
        every { scheduler.entity(any(), any(), any()) } returns Unit
        every { scheduler.delayedEntity(any(), any(), any(), any()) } returns null
        return scheduler
    }

    private fun onlinePlayer(id: UUID): Player {
        val world = mockk<World>()
        every { world.name } returns "world"
        every { world.key } returns NamespacedKey.minecraft("overworld")
        every { world.environment } returns World.Environment.NORMAL
        val online = mockk<Player>(relaxed = true)
        every { online.uniqueId } returns id
        every { online.name } returns "Alex"
        every { online.world } returns world
        every { online.inventory } returns inventory
        every { online.isOnline } returns true
        every { online.hasPermission(any<String>()) } returns true
        every { Bukkit.getPlayer(id) } returns online
        return online
    }

    private fun animatedCrate(template: String): CrateDefinition {
        val won = Prize(
            id = WON,
            name = "Won",
            tier = null,
            weight = 1,
            broadcast = false,
            broadcastMessage = "",
            items = listOf(PrizeItem("DIAMOND", amount = 1)),
            commands = listOf("reward %player%"),
            messages = listOf("<green>win</green>"),
            grants = listOf(PrizeGrant.CurrencyGrant(BigDecimal("500"), setting = "prizes.won.grants[0].amount")),
        )
        return CrateDefinition(
            id = "animated",
            name = "Animated",
            type = CrateType.Unknown,
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = listOf(won, won.copy(id = DECOY, name = "Decoy", items = emptyList(), commands = emptyList(), grants = emptyList())),
            animation = CrateAnimationConfig(enabled = true, template = template, durationTicks = ANIMATION_TICKS),
        )
    }

    /** A repeating animation task: its [step] and its [handle]. */
    private class RunningAnimation(val step: Runnable, val handle: ScheduledTask)

    private companion object {
        const val WON = "won"
        const val DECOY = "decoy"
        const val STORAGE_SLOTS = 36
        const val ANIMATION_TICKS = 20
        const val FRAMES_BEFORE_ERROR = 3
    }
}
