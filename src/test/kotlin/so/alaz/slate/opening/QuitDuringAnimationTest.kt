package so.alaz.slate.opening

import io.mockk.coEvery
import io.mockk.clearMocks
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import io.papermc.paper.threadedregions.scheduler.ScheduledTask
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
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
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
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
import so.alaz.slate.gui.animation.AnimationItemFactory
import so.alaz.slate.key.KeyService
import so.alaz.slate.key.KeyType
import so.alaz.slate.player.ClaimService
import so.alaz.slate.player.ClaimSummary
import so.alaz.slate.prize.PrizeEngine
import so.alaz.slate.storage.ClosedOperation
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem
import so.alaz.slate.storage.PendingPrize
import so.alaz.slate.storage.StorageService
import so.alaz.slate.util.ItemUtil
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.Scheduler

/**
 * A player who quits or is kicked during the opening animation of each template: the animation stops, the prize is
 * kept pending with a receipt that shows it, the open lock is released, and the prize is claimable once the player
 * rejoins. The live server check on Paper and Folia is not covered here.
 */
class QuitDuringAnimationTest {
    private lateinit var player: Player
    private lateinit var inventory: PlayerInventory
    private lateinit var slots: InventorySlots
    private lateinit var animationInventory: Inventory
    private val reported = CopyOnWriteArrayList<Pair<String, Throwable>>()
    private val animations = CopyOnWriteArrayList<RunningAnimation>()

    @BeforeEach
    fun setup() {
        val reports = ErrorReports()
        reports.install({ source, error -> reported += source to error }, { source, error -> reported += source to error })
        LogUtil.init(Logger.getAnonymousLogger().apply { useParentHandlers = false }, reports)
        mockkStatic(Bukkit::class)
        mockkObject(ItemUtil)
        FakeItemCodec.install()
        mockkObject(AnimationItemFactory)
        every { AnimationItemFactory.fromPrize(any()) } answers { mockk<ItemStack>(relaxed = true) }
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
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
    }

    @ParameterizedTest
    @ValueSource(strings = ["csgo", "slot-machine", "agency-pick"])
    fun `a quit during the animation keeps the prize pending, releases the open lock and leaves the prize claimable`(
        template: String,
    ) = runTest {
        assertQuitKeepsPrizePending(template) { gui -> gui.onQuit(quitEvent(player)) }
    }

    @ParameterizedTest
    @ValueSource(strings = ["csgo", "slot-machine", "agency-pick"])
    fun `a kick that closes the animation menu keeps the prize pending, releases the open lock and leaves the prize claimable`(
        template: String,
    ) = runTest {
        assertQuitKeepsPrizePending(template) { gui ->
            gui.onInventoryClose(disconnectClose(player))
            gui.onQuit(quitEvent(player))
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["csgo", "slot-machine", "agency-pick"])
    fun `a player who retires during the animation without a quit event has the prize kept pending`(
        template: String,
    ) = runTest {
        assertQuitKeepsPrizePending(template, stopsTask = false) { _ -> animations.last().retired.run() }
    }

    /**
     * Opens a crate whose animation uses [template], lets the animation render a few frames, and has the player leave
     * through [leave]. Asserts that the animation stopped, cancelling its task when [stopsTask], nothing reached the player, the receipt shows the items,
     * messages and commands pending and the grant paid, and that the player, rejoined, can open the crate again at
     * once and claim the prize kept pending, each part given once, which closes the receipt.
     */
    private suspend fun TestScope.assertQuitKeepsPrizePending(
        template: String,
        stopsTask: Boolean = true,
        leave: (GuiService) -> Unit,
    ) {
        val playerId = player.uniqueId
        val crate = animatedCrate(template)
        val prize = crate.prizes.first()
        val dispatcher = SplitDispatcher()
        val economy = FakeVaultEconomy(dispatcher)
        val storage = mockk<StorageService>(relaxed = true)
        val receipts = stubReceipts(storage)
        coEvery { storage.getCooldown(any(), any()) } returns null
        coEvery { storage.countOpens(any(), any()) } returns 0
        val pending = CopyOnWriteArrayList<PrizeSnapshot>()
        coEvery { storage.addPendingSnapshot(playerId, crate.id, prize.id, capture(pending), any()) } returns Unit
        val keyService = mockk<KeyService>()
        coEvery { keyService.countKeys(any(), crate, KeyType.Virtual) } returns crate.requiredKeys
        coEvery { keyService.consumeKey(any(), crate, KeyType.Virtual) } returns true
        val prizeEngine = mockk<PrizeEngine>()
        coEvery { prizeEngine.select(crate, null, 0) } returns selection(prize)
        val gui = GuiService(mockk(relaxed = true), scheduler(), dispatcher, this) { PluginConfig() }
        assertEquals(template, gui.templateFor(crate.animation!!).id)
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
        val openService = OpenService(crateManager, keyService, pipeline)

        val quitting = async { openService.openFromInteraction(player, crate, null) }
        testScheduler.runCurrent()
        val animation = animations.single()
        repeat(FRAMES_BEFORE_QUIT) { animation.step.run() }
        verify(atLeast = 1) { animationInventory.setItem(any(), any()) }
        assertFalse(quitting.isCompleted)

        every { player.isOnline } returns false
        every { Bukkit.getPlayer(playerId) } returns null
        leave(gui)
        testScheduler.runCurrent()

        assertEquals(OpeningResult.Failure(FailureReason.DELIVERY_FAILED), quitting.await())
        verify(exactly = if (stopsTask) 1 else 0) { animation.handle.cancel() }
        clearMocks(animationInventory, answers = false, childMocks = false, exclusionRules = false)
        repeat(FRAMES_BEFORE_QUIT) { animation.step.run() }
        verify(exactly = 0) { animationInventory.setItem(any(), any()) }
        verify(exactly = 0) { inventory.addItem(*anyVararg()) }
        verify(exactly = 0) { Bukkit.dispatchCommand(any(), any()) }
        assertEquals(listOf(BigDecimal("500")), economy.deposits)
        assertEquals(
            listOf(
                PrizeSnapshot(
                    items = listOf(SnapshotItem.Stack(FakeItemCodec.encoded(Material.DIAMOND), 1)),
                    commands = listOf("reward %player%"),
                    messages = listOf("<green>win</green>"),
                ),
            ),
            pending.toList(),
        )
        val receipt = receipts.values.single()
        assertEquals(OpenOperationState.RECOVERABLE, receipt.state)
        assertEquals(prize.id, receipt.prizeId)
        assertEquals(
            listOf(
                DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 1: DIAMOND"),
                DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.CONFIRMED, "500"),
                DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.PENDING, "1 message(s)"),
                DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PENDING, "reward %player%"),
            ),
            receipt.deliverySteps,
        )
        assertTrue(receipt.errorMessage.orEmpty().contains("player left during the opening"), receipt.errorMessage)
        coVerify(exactly = 1) {
            storage.advanceOpenOperation(
                receipt.operationId,
                setOf(OpenOperationState.PRIZE_SELECTED),
                match { it.to == OpenOperationState.RECOVERABLE && it.step == "player left during the opening, prize queued pending" },
            )
        }
        coVerify(exactly = 1) { storage.logOpen(playerId, crate.id, prize.id, prize.name, KeyType.Virtual) }
        assertEquals(emptyList<Pair<String, Throwable>>(), reported.toList())

        val rejoined = onlinePlayer(playerId)
        val reopening = async { openService.openFromInteraction(rejoined, crate, null) }
        testScheduler.runCurrent()
        val replay = animations.last()
        assertTrue(replay !== animation, "the rejoined player's opening plays its own animation")
        repeat(ANIMATION_TICKS) { replay.step.run() }
        testScheduler.runCurrent()

        assertEquals(OpeningResult.Success(prize.id), reopening.await())
        assertEquals(mapOf(Material.DIAMOND to 1), slots.given)
        coEvery { storage.getPendingPrizes(playerId) } returns listOf(
            PendingPrize(crate.id, prize.id, Instant.now(), snapshot = pending.single(), operationId = receipt.operationId, id = 7),
        )
        val sent = CopyOnWriteArrayList<String>()
        val claims = ClaimService(storage, crateManager, dispatcher) { _, message, _ -> sent += message }
        assertEquals(ClaimSummary(total = 1, delivered = 1, remaining = 0), claims.claimPending(rejoined))
        assertEquals(mapOf(Material.DIAMOND to 2), slots.given)
        assertEquals(listOf("<green>win</green>"), sent.toList())
        coVerify(exactly = 1) { storage.takePendingPrizes(playerId, listOf(7L), any(), any()) }
        coVerify(exactly = 1) { storage.settleClaim(playerId, any(), any(), emptyList(), listOf(ClosedOperation(receipt.operationId))) }
        verify(exactly = 2) { Bukkit.dispatchCommand(any(), "reward Alex") }
        assertEquals(listOf(BigDecimal("500"), BigDecimal("500")), economy.deposits)
        assertNotNull(receipts.values.firstOrNull { it.state == OpenOperationState.DELIVERED })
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
            animations += RunningAnimation(Runnable { if (!cancelled) step.run() }, thirdArg(), handle)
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

    private fun quitEvent(player: Player): PlayerQuitEvent {
        val event = mockk<PlayerQuitEvent>()
        every { event.player } returns player
        return event
    }

    /** The close of the animation menu that a disconnect, such as a kick, makes before the quit event. */
    private fun disconnectClose(player: Player): InventoryCloseEvent {
        val event = mockk<InventoryCloseEvent>()
        every { event.inventory } returns animationInventory
        every { event.player } returns player
        every { event.reason } returns InventoryCloseEvent.Reason.DISCONNECT
        return event
    }

    private fun animatedCrate(template: String): CrateDefinition {
        val won = Prize(
            id = "won",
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
            prizes = listOf(won, won.copy(id = "decoy", name = "Decoy", items = emptyList(), commands = emptyList(), grants = emptyList())),
            animation = CrateAnimationConfig(enabled = true, template = template, durationTicks = ANIMATION_TICKS),
        )
    }

    /** A repeating animation task: its [step], the [retired] callback Paper runs when the player retires, its [handle]. */
    private class RunningAnimation(val step: Runnable, val retired: Runnable, val handle: ScheduledTask)

    private companion object {
        const val STORAGE_SLOTS = 36
        const val ANIMATION_TICKS = 20
        const val FRAMES_BEFORE_QUIT = 6
    }
}
