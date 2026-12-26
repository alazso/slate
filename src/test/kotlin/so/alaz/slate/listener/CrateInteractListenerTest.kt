package so.alaz.slate.listener

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.NamespacedKey
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDamageAbortEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.RegisteredListener
import org.bukkit.Material
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.AnchorProtectionConfig
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateEligibilityService
import so.alaz.slate.crate.CrateInteractionConfig
import so.alaz.slate.crate.CrateLeftClickAction
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.anchor.AnchorService
import so.alaz.slate.display.DisplayService
import so.alaz.slate.gui.GuiService
import so.alaz.slate.key.KeyService
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.key.KeyType
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.opening.OpenService
import so.alaz.slate.opening.OpeningPipeline
import so.alaz.slate.opening.OpeningResult
import org.bukkit.inventory.ItemStack
import so.alaz.slate.crate.Prize
import org.bukkit.event.Event.Result.DENY
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class CrateInteractListenerTest {
    private val online = CopyOnWriteArrayList<Player>()

    @BeforeEach
    fun setUp() {
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(any<UUID>()) } answers { online.firstOrNull { it.uniqueId == firstArg<UUID>() } }
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    /** A relaxed player that [Bukkit.getPlayer] finds online under its id. */
    private fun onlinePlayer(): Player {
        val id = UUID.randomUUID()
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns id
        online += player
        return player
    }

    /**
     * Calls [event] on the handlers of [listeners] as the server calls them: in the order of their priority, then of
     * [listeners], skipping a handler that ignores cancelled events once [event] is cancelled.
     */
    private fun callEvent(event: Event, vararg listeners: Listener) {
        val plugin = mockk<Plugin>()
        listeners.flatMap { listener ->
            listener.javaClass.declaredMethods.mapNotNull { method ->
                val handler = method.getAnnotation(EventHandler::class.java) ?: return@mapNotNull null
                if (method.parameterTypes.singleOrNull()?.isInstance(event) != true) return@mapNotNull null
                method.isAccessible = true
                val executor = EventExecutor { target, called -> method.invoke(target, called) }
                RegisteredListener(listener, executor, handler.priority, plugin, handler.ignoreCancelled)
            }
        }.sortedBy { it.priority.slot }.forEach { it.callEvent(event) }
    }

    @Test
    fun `non-admin cannot break anchored block`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 20.0, 64.0, 20.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("slate.admin.anchor.set") } returns false
        every { player.hasPermission("slate.admin.anchor.remove") } returns false
        val event = mockk<BlockBreakEvent>(relaxed = true)
        every { event.block } returns block
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns "demo"

        listener.onBlockBreak(event)

        io.mockk.verify(exactly = 1) { event.isCancelled = true }
    }

    @Test
    fun `admin can break anchored block`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 20.0, 64.0, 20.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = mockk<Player>(relaxed = true)
        every { player.hasPermission("slate.admin.anchor.set") } returns true
        every { player.hasPermission("slate.admin.anchor.remove") } returns false
        every { player.isSneaking } returns true
        val event = mockk<BlockBreakEvent>(relaxed = true)
        every { event.block } returns block
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns "demo"

        listener.onBlockBreak(event)

        io.mockk.verify(exactly = 0) { event.isCancelled = true }
    }

    @Test
    fun `admin break removes anchor automatically`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 20.0, 64.0, 20.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        every { player.hasPermission("slate.admin.anchor.set") } returns true
        every { player.hasPermission("slate.admin.anchor.remove") } returns false
        every { player.isSneaking } returns true
        val event = BlockBreakEvent(block, player)
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { anchorService.removeAnchor(location) } returns true

        callEvent(event, listener)
        kotlinx.coroutines.yield()

        assertFalse(event.isCancelled)
        coVerify(exactly = 1) { anchorService.removeAnchor(location) }
    }

    @Test
    fun `a refused player thread ends the interaction without an uncaught error`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val uncaught = CopyOnWriteArrayList<Throwable>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Unconfined + CoroutineExceptionHandler { _, failure -> uncaught += failure })
        val listener = CrateInteractListener(scope, keyService, openService, anchorService, dispatcher)

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 20.0, 64.0, 20.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val playerId = UUID.randomUUID()
        val player = mockk<Player>(relaxed = true)
        every { player.uniqueId } returns playerId
        every { player.hasPermission("slate.admin.anchor.set") } returns true
        val event = mockk<BlockBreakEvent>(relaxed = true)
        every { event.block } returns block
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { anchorService.removeAnchor(location) } returns true

        listener.onBlockBroken(event)
        job.children.toList().joinAll()

        coVerify(exactly = 1) { anchorService.removeAnchor(location) }
        assertEquals(listOf(ThreadTag.entity(playerId)), dispatcher.tags())
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    @Test
    fun `anchor break confirmation requires second attempt when enabled`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(
            this,
            keyService,
            openService,
            anchorService,
            FakeDispatcher(),
            configProvider = {
                PluginConfig(
                    anchors = AnchorProtectionConfig(
                        breakConfirmEnabled = true,
                        breakConfirmWindowSeconds = 5L,
                    ),
                )
            },
        )

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 20.0, 64.0, 20.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        every { player.hasPermission("slate.admin.anchor.set") } returns false
        every { player.hasPermission("slate.admin.anchor.remove") } returns true
        every { player.isSneaking } returns true
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { anchorService.removeAnchor(location) } returns true

        val first = BlockBreakEvent(block, player)
        callEvent(first, listener)
        kotlinx.coroutines.yield()
        assertTrue(first.isCancelled)
        coVerify(exactly = 0) { anchorService.removeAnchor(location) }

        val second = BlockBreakEvent(block, player)
        callEvent(second, listener)
        kotlinx.coroutines.yield()
        assertFalse(second.isCancelled)
        coVerify(exactly = 1) { anchorService.removeAnchor(location) }
    }

    /**
     * An anchor of the crate `demo` at a block, with a [CrateInteractListener] whose break confirmation is on with a
     * window of 5 seconds and reads the time from [now], and a sneaking [player] who can remove anchors.
     */
    private inner class AnchorBreakFixture(
        scope: CoroutineScope,
        leftClickAction: CrateLeftClickAction = CrateLeftClickAction.NONE,
        confirm: Boolean = true,
    ) {
        var now = 0L
        val messages = mockk<SlateMessages>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val player = onlinePlayer()
        val location: Location
        val listener = CrateInteractListener(
            scope,
            mockk(relaxed = true),
            mockk(relaxed = true),
            anchorService,
            FakeDispatcher(),
            configProvider = {
                PluginConfig(anchors = AnchorProtectionConfig(breakConfirmEnabled = confirm, breakConfirmWindowSeconds = 5L))
            },
            breakConfirmations = AnchorBreakConfirmations { now },
        )
        private val block = mockk<Block>()

        init {
            val world = mockk<World>()
            every { world.key } returns NamespacedKey.minecraft("world")
            location = Location(world, 40.0, 64.0, 40.0)
            every { block.location } returns location
            every { anchorService.crateIdAtCached(location) } returns "demo"
            coEvery { anchorService.removeAnchor(location) } returns true
            every { player.hasPermission(any<String>()) } returns false
            every { player.hasPermission("slate.admin.anchor.remove") } returns true
            every { player.isSneaking } returns true
            val crate = CrateDefinition(
                id = "demo",
                name = "Demo",
                interaction = CrateInteractionConfig(leftClickAction = leftClickAction),
                keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
                prizes = emptyList(),
            )
            val crateManager = mockk<CrateManager>(relaxed = true)
            every { crateManager.byId("demo") } returns crate
            every { SlateAPI.crateManager() } returns crateManager
            every { SlateAPI.messages() } returns messages
            every { SlateAPI.displayService() } returns null
            every { SlateAPI.guiService() } returns null
            every { SlateAPI.crateEligibilityService() } returns null
        }

        /** A left click of [player] on the block at [millis], which starts a dig when it is not cancelled. */
        fun leftClickAt(millis: Long): PlayerInteractEvent {
            now = millis
            val event = mockk<PlayerInteractEvent>(relaxed = true)
            every { event.hand } returns EquipmentSlot.HAND
            every { event.action } returns Action.LEFT_CLICK_BLOCK
            every { event.clickedBlock } returns block
            every { event.item } returns null
            every { event.player } returns player
            listener.onInteract(event)
            return event
        }

        /**
         * The break of the block by [player] at [millis], when the dig ends, called on [listener] and then on [others]
         * as the server calls them.
         */
        fun breakAt(millis: Long, vararg others: Listener): BlockBreakEvent {
            now = millis
            val event = BlockBreakEvent(block, player)
            callEvent(event, listener, *others)
            return event
        }

        /** [player] stops breaking the block at [millis] before it breaks. */
        fun abortDigAt(millis: Long) {
            now = millis
            callEvent(BlockDamageAbortEvent(player, block, mockk(relaxed = true)), listener)
        }
    }

    @Test
    fun `an anchor manager's sneaking left click starts the dig`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)

            val click = fixture.leftClickAt(0)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 0) { click.isCancelled = true }
            io.mockk.verify(exactly = 0) { click.setUseInteractedBlock(DENY) }
            io.mockk.verify(exactly = 0) { click.setUseItemInHand(DENY) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `an anchor manager's left click without sneaking is cancelled, so no creative or survival break starts`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this, confirm = false)
            every { fixture.player.isSneaking } returns false

            val click = fixture.leftClickAt(0)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 1) { click.isCancelled = true }
            io.mockk.verify(exactly = 1) { click.setUseInteractedBlock(DENY) }
            io.mockk.verify(exactly = 1) { click.setUseItemInHand(DENY) }
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a break by a manager who does not sneak is refused and keeps the anchor`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this, confirm = false)

            fixture.leftClickAt(0)
            every { fixture.player.isSneaking } returns false
            val broken = fixture.breakAt(20_000)
            testScheduler.runCurrent()

            assertTrue(broken.isCancelled)
            io.mockk.verify(exactly = 1) {
                fixture.messages.send(fixture.player, MessageKeys.ANCHOR_BREAK_SNEAK_REQUIRED, any())
            }
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a break another plugin cancels after Slate's handler keeps the anchor and its hologram`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this, confirm = false)
            val displays = mockk<DisplayService>(relaxed = true)
            every { SlateAPI.displayService() } returns displays
            val claims = object : Listener {
                @EventHandler(priority = EventPriority.HIGH)
                fun refuse(event: BlockBreakEvent) {
                    event.isCancelled = true
                }
            }

            fixture.leftClickAt(0)
            val refused = fixture.breakAt(1_000, claims)
            testScheduler.runCurrent()

            assertTrue(refused.isCancelled)
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }
            io.mockk.verify { displays wasNot io.mockk.Called }
            io.mockk.verify(exactly = 0) { fixture.messages.send(fixture.player, MessageKeys.ANCHOR_BREAK_REMOVED, any()) }

            fixture.leftClickAt(2_000)
            val broken = fixture.breakAt(3_000)
            testScheduler.runCurrent()

            assertFalse(broken.isCancelled)
            coVerify(exactly = 1) { fixture.anchorService.removeAnchor(fixture.location) }
            io.mockk.verify(exactly = 1) { displays.removeDisplayGroupAt("crate", "demo", any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a confirming dig the player stops confirms no later break`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)

            fixture.leftClickAt(0)
            fixture.breakAt(1_000)
            fixture.leftClickAt(2_000)
            fixture.abortDigAt(3_000)
            val late = fixture.breakAt(400_000)
            testScheduler.runCurrent()

            assertTrue(late.isCancelled)
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a left click of a player who cannot manage anchors is cancelled, so no dig starts`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)
            every { fixture.player.hasPermission(any<String>()) } returns false
            every { fixture.player.isSneaking } returns true

            val click = fixture.leftClickAt(0)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 1) { click.isCancelled = true }
            io.mockk.verify(exactly = 1) { click.setUseInteractedBlock(DENY) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `an anchor manager sneaks to break a crate that opens its preview on a left click`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this, leftClickAction = CrateLeftClickAction.OPEN_PREVIEW)

            every { fixture.player.isSneaking } returns false
            val previewClick = fixture.leftClickAt(0)
            testScheduler.runCurrent()
            every { fixture.player.isSneaking } returns true
            val breakClick = fixture.leftClickAt(1_000)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 1) { previewClick.isCancelled = true }
            io.mockk.verify(exactly = 0) { breakClick.isCancelled = true }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `in survival a confirming dig started within the window removes the anchor however long the block takes`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)

            fixture.leftClickAt(0)
            val first = fixture.breakAt(20_000)
            testScheduler.runCurrent()

            assertTrue(first.isCancelled)
            io.mockk.verify(exactly = 1) {
                fixture.messages.send(fixture.player, MessageKeys.ANCHOR_BREAK_CONFIRM_REQUIRED, any())
            }
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }

            val confirming = fixture.leftClickAt(24_000)
            val second = fixture.breakAt(46_500)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 0) { confirming.isCancelled = true }
            assertFalse(second.isCancelled)
            coVerify(exactly = 1) { fixture.anchorService.removeAnchor(fixture.location) }
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.ANCHOR_BREAK_REMOVED, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a dig started after the window ends asks for the confirmation again`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)

            fixture.leftClickAt(0)
            fixture.breakAt(3_000)
            fixture.leftClickAt(8_001)
            val late = fixture.breakAt(11_000)
            testScheduler.runCurrent()

            assertTrue(late.isCancelled)
            io.mockk.verify(exactly = 2) {
                fixture.messages.send(fixture.player, MessageKeys.ANCHOR_BREAK_CONFIRM_REQUIRED, any())
            }
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }

            fixture.leftClickAt(15_000)
            fixture.breakAt(40_000)
            testScheduler.runCurrent()

            coVerify(exactly = 1) { fixture.anchorService.removeAnchor(fixture.location) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a manager's break removes the anchor at once when the confirmation is off`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this, confirm = false)

            val click = fixture.leftClickAt(0)
            val broken = fixture.breakAt(30_000)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 0) { click.isCancelled = true }
            assertFalse(broken.isCancelled)
            coVerify(exactly = 1) { fixture.anchorService.removeAnchor(fixture.location) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `quitting drops the armed confirmation`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchorBreakFixture(this)

            fixture.leftClickAt(0)
            fixture.breakAt(1_000)
            val quit = mockk<PlayerQuitEvent>()
            every { quit.player } returns fixture.player
            fixture.listener.onQuit(quit)
            fixture.leftClickAt(2_000)
            val afterQuit = fixture.breakAt(3_000)
            testScheduler.runCurrent()

            assertTrue(afterQuit.isCancelled)
            coVerify(exactly = 0) { fixture.anchorService.removeAnchor(any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `anchor interaction uses open service even without key item`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 10.0, 64.0, 10.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.RIGHT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns null
        every { event.player } returns player

        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            type = CrateType.Unknown,
            keyDefinition = KeyDefinition("Key", emptyList(), org.bukkit.Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = listOf(
                Prize(
                    id = "p1",
                    name = "Prize",
                    tier = null,
                    weight = 1,
                    chance = null,
                    broadcast = false,
                    broadcastMessage = "",
                    items = emptyList(),
                    commands = emptyList(),
                    messages = emptyList(),
                ),
            ),
        )
        val crateManager = mockk<CrateManager>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { crateManager.byId("demo") } returns crate
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { openService.openFromInteraction(player, crate, null) } returns so.alaz.slate.opening.OpeningResult.Success("p1")

        try {
            listener.onInteract(event)
            kotlinx.coroutines.yield()

            io.mockk.verify(exactly = 1) { event.isCancelled = true }
            io.mockk.verify(exactly = 1) { event.setUseInteractedBlock(DENY) }
            io.mockk.verify(exactly = 1) { event.setUseItemInHand(DENY) }
            coVerify(exactly = 1) { openService.openFromInteraction(player, crate, null) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `non-anchor interaction still resolves key item`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 15.0, 64.0, 15.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        val item = mockk<ItemStack>(relaxed = true)
        every { item.clone() } returns item
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.RIGHT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns item
        every { event.player } returns player

        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            type = CrateType.Unknown,
            keyDefinition = KeyDefinition("Key", emptyList(), org.bukkit.Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = listOf(
                Prize(
                    id = "p1",
                    name = "Prize",
                    tier = null,
                    weight = 1,
                    chance = null,
                    broadcast = false,
                    broadcastMessage = "",
                    items = emptyList(),
                    commands = emptyList(),
                    messages = emptyList(),
                ),
            ),
        )

        every { anchorService.crateIdAtCached(location) } returns null
        every { keyService.getCrateForKey(item) } returns crate

        listener.onInteract(event)
        io.mockk.verify(exactly = 1) { event.isCancelled = true }
        io.mockk.verify(exactly = 1) { event.setUseItemInHand(DENY) }
        io.mockk.verify(exactly = 1) { event.setUseInteractedBlock(DENY) }
        coVerify(exactly = 0) { openService.openFromInteraction(any(), any(), any()) }

        kotlinx.coroutines.yield()
        coVerify(exactly = 1) { openService.openFromInteraction(player, crate, item) }
    }

    @Test
    fun `non-anchor interaction with a non-key item leaves the click alone`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 16.0, 64.0, 16.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = mockk<Player>(relaxed = true)
        val item = mockk<ItemStack>(relaxed = true)
        every { item.clone() } returns item
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.RIGHT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns item
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns null
        every { keyService.getCrateForKey(item) } returns null

        listener.onInteract(event)
        kotlinx.coroutines.yield()

        io.mockk.verify(exactly = 0) { event.isCancelled = true }
        io.mockk.verify(exactly = 0) { event.setUseItemInHand(DENY) }
        coVerify(exactly = 0) { openService.openFromInteraction(any(), any(), any()) }
    }

    @Test
    fun `left click anchor does not open crate when preview action is configured`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, keyService, openService, anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 10.0, 64.0, 10.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        every { player.hasPermission("slate.player.preview") } returns true
        every { player.hasPermission("slate.preview.demo") } returns true
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.LEFT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns null
        every { event.player } returns player

        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            type = CrateType.Unknown,
            interaction = CrateInteractionConfig(leftClickAction = CrateLeftClickAction.OPEN_PREVIEW),
            preview = so.alaz.slate.crate.CratePreviewConfig(enabled = true),
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = listOf(
                Prize(
                    id = "p1",
                    name = "Prize",
                    tier = null,
                    weight = 1,
                    chance = null,
                    broadcast = false,
                    broadcastMessage = "",
                    items = emptyList(),
                    commands = emptyList(),
                    messages = emptyList(),
                ),
            ),
        )
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crateEligibility = mockk<CrateEligibilityService>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.crateEligibilityService() } returns crateEligibility
        every { SlateAPI.guiService() } returns null
        every { crateManager.byId("demo") } returns crate
        every { anchorService.crateIdAtCached(location) } returns "demo"
        every { crateEligibility.canPreview(player, crate) } returns so.alaz.slate.crate.CrateOpenEligibility(true)

        try {
            listener.onInteract(event)
            kotlinx.coroutines.yield()

            io.mockk.verify(exactly = 1) { event.isCancelled = true }
            coVerify(exactly = 0) { openService.openFromInteraction(player, crate, null) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a left click preview reads the permissions and the preview eligibility in one task on the player's thread`() = runTest {
        val anchorService = mockk<AnchorService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val listener = CrateInteractListener(this, mockk(relaxed = true), mockk(relaxed = true), anchorService, dispatcher)

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 11.0, 64.0, 11.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        every { player.hasPermission(any<String>()) } returns true
        every { player.isPermissionSet(any<String>()) } returns true
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.LEFT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns null
        every { event.player } returns player

        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            interaction = CrateInteractionConfig(leftClickAction = CrateLeftClickAction.OPEN_PREVIEW),
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = emptyList(),
        )
        val crateManager = mockk<CrateManager>()
        val crateEligibility = mockk<CrateEligibilityService>()
        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.crateEligibilityService() } returns crateEligibility
        every { SlateAPI.guiService() } returns null
        every { crateManager.byId("demo") } returns crate
        every { anchorService.crateIdAtCached(location) } returns "demo"
        every { crateEligibility.canPreview(player, crate) } returns so.alaz.slate.crate.CrateOpenEligibility(true)

        try {
            dispatcher.hold()
            listener.onInteract(event)
            testScheduler.runCurrent()

            assertEquals(1, dispatcher.held())
            io.mockk.verify(exactly = 0) { player.hasPermission(any<String>()) }
            io.mockk.verify(exactly = 0) { player.isPermissionSet(any<String>()) }
            io.mockk.verify(exactly = 0) { crateEligibility.canPreview(any(), any()) }

            dispatcher.runHeld()

            io.mockk.verify(exactly = 1) { player.hasPermission("slate.player.preview") }
            io.mockk.verify(exactly = 1) { player.isPermissionSet("slate.preview.demo") }
            io.mockk.verify(exactly = 1) { player.hasPermission("slate.preview.demo") }
            io.mockk.verify(exactly = 1) { crateEligibility.canPreview(player, crate) }
            assertEquals(listOf(ThreadTag.entity(player.uniqueId)), dispatcher.tags())
            testScheduler.runCurrent()
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a left click on a crate whose preview menu is off sends the chat preview`() = runTest {
        val anchorService = mockk<AnchorService>(relaxed = true)
        val listener = CrateInteractListener(this, mockk(relaxed = true), mockk(relaxed = true), anchorService, FakeDispatcher())

        val world = mockk<World>()
        every { world.key } returns NamespacedKey.minecraft("world")
        val location = Location(world, 12.0, 64.0, 12.0)
        val block = mockk<Block>()
        every { block.location } returns location

        val player = onlinePlayer()
        every { player.hasPermission(any<String>()) } returns true
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.LEFT_CLICK_BLOCK
        every { event.clickedBlock } returns block
        every { event.item } returns null
        every { event.player } returns player

        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            interaction = CrateInteractionConfig(leftClickAction = CrateLeftClickAction.OPEN_PREVIEW),
            preview = so.alaz.slate.crate.CratePreviewConfig(enabled = false),
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = emptyList(),
        )
        val crateManager = mockk<CrateManager>(relaxed = true)
        val crateEligibility = mockk<CrateEligibilityService>()
        val messages = mockk<SlateMessages>(relaxed = true)
        val guiService = mockk<GuiService>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.crateManager() } returns crateManager
        every { SlateAPI.crateEligibilityService() } returns crateEligibility
        every { SlateAPI.guiService() } returns guiService
        every { SlateAPI.messages() } returns messages
        every { crateManager.byId("demo") } returns crate
        every { anchorService.crateIdAtCached(location) } returns "demo"
        every { crateEligibility.canPreview(player, crate) } returns so.alaz.slate.crate.CrateOpenEligibility(true)

        try {
            listener.onInteract(event)
            testScheduler.runCurrent()

            coVerify(exactly = 0) { guiService.openGui(any(), any()) }
            io.mockk.verify(exactly = 1) { messages.send(player, MessageKeys.PREVIEW_HEADER, any()) }
            io.mockk.verify(exactly = 1) { messages.send(player, MessageKeys.PREVIEW_TIERS, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    /** A crate anchored at a block, opened by right-clicks through a real [OpenService] with 5 virtual keys. */
    private inner class AnchoredOpenFixture(scope: CoroutineScope) {
        var now = 0L
        var keys = 5
        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            type = CrateType.Unknown,
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = emptyList(),
        )
        val player = onlinePlayer()
        val messages = mockk<SlateMessages>(relaxed = true)
        val pipeline = mockk<OpeningPipeline>()
        private val anchorService = mockk<AnchorService>(relaxed = true)
        private val crateManager = mockk<CrateManager>()
        private val listener = CrateInteractListener(
            scope,
            mockk(relaxed = true),
            OpenService(crateManager, mockk(relaxed = true), pipeline),
            anchorService,
            FakeDispatcher(),
            openClicks = OpenClickThrottle(windowMillis = 500L, clock = { now }),
        )
        private val event = mockk<PlayerInteractEvent>(relaxed = true)

        init {
            val world = mockk<World>()
            every { world.key } returns NamespacedKey.minecraft("world")
            val location = Location(world, 30.0, 64.0, 30.0)
            val block = mockk<Block>()
            every { block.location } returns location
            every { event.hand } returns EquipmentSlot.HAND
            every { event.action } returns Action.RIGHT_CLICK_BLOCK
            every { event.clickedBlock } returns block
            every { event.item } returns null
            every { event.player } returns player
            every { anchorService.crateIdAtCached(location) } returns crate.id
            every { crateManager.byId(crate.id) } returns crate
            every { SlateAPI.crateManager() } returns crateManager
            every { SlateAPI.messages() } returns messages
            coEvery { pipeline.execute(player, crate, KeyType.Virtual, any(), any(), any()) } coAnswers {
                if (keys == 0) {
                    OpeningResult.Failure(FailureReason.NO_KEY)
                } else {
                    keys--
                    OpeningResult.Success("p1")
                }
            }
        }

        fun clickAt(millis: Long) {
            now = millis
            listener.onInteract(event)
        }
    }

    @Test
    fun `double and held right-clicks on an anchor consume one key per deliberate click and show the message once per run`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchoredOpenFixture(this)

            fixture.clickAt(0)
            testScheduler.runCurrent()
            fixture.clickAt(120)
            testScheduler.runCurrent()

            assertEquals(4, fixture.keys)
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }

            for (millis in 1000L..3000L step 200L) {
                fixture.clickAt(millis)
                testScheduler.runCurrent()
            }

            assertEquals(3, fixture.keys)
            io.mockk.verify(exactly = 2) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }

            fixture.clickAt(4000)
            testScheduler.runCurrent()

            assertEquals(2, fixture.keys)
            io.mockk.verify(exactly = 2) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
            io.mockk.verify(exactly = 2) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a double click that fails for another reason shows only that reason`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchoredOpenFixture(this)
            fixture.keys = 0

            fixture.clickAt(0)
            testScheduler.runCurrent()
            fixture.clickAt(120)
            testScheduler.runCurrent()
            fixture.clickAt(240)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
            io.mockk.verify(exactly = 1) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_NO_KEY, any()) }
            io.mockk.verify(exactly = 0) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a double click whose open fails after the second click shows only the failure`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchoredOpenFixture(this)
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.pipeline.execute(fixture.player, fixture.crate, KeyType.Virtual, any(), any(), any()) } coAnswers {
                release.await()
                OpeningResult.Failure(FailureReason.NO_KEY)
            }

            fixture.clickAt(0)
            testScheduler.runCurrent()
            fixture.clickAt(120)
            testScheduler.runCurrent()
            fixture.clickAt(320)
            testScheduler.runCurrent()

            io.mockk.verify(exactly = 0) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }

            release.complete(Unit)
            testScheduler.runCurrent()
            fixture.clickAt(520)
            testScheduler.runCurrent()

            assertEquals(5, fixture.keys)
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
            io.mockk.verify(exactly = 1) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_NO_KEY, any()) }
            io.mockk.verify(exactly = 0) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a held right-click during a slow open shows the message once after the crate opened`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchoredOpenFixture(this)
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.pipeline.execute(fixture.player, fixture.crate, KeyType.Virtual, any(), any(), any()) } coAnswers {
                fixture.keys--
                release.await()
                OpeningResult.Success("p1")
            }

            for (millis in 0L..400L step 200L) {
                fixture.clickAt(millis)
                testScheduler.runCurrent()
            }

            io.mockk.verify(exactly = 0) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }

            release.complete(Unit)
            testScheduler.runCurrent()
            for (millis in 600L..1000L step 200L) {
                fixture.clickAt(millis)
                testScheduler.runCurrent()
            }

            assertEquals(4, fixture.keys)
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
            io.mockk.verify(exactly = 1) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `a click during a running opening is refused once with the message and consumes no key`() = runTest {
        mockkObject(SlateAPI)
        try {
            val fixture = AnchoredOpenFixture(this)
            val release = CompletableDeferred<Unit>()
            coEvery { fixture.pipeline.execute(fixture.player, fixture.crate, KeyType.Virtual, any(), any(), any()) } coAnswers {
                fixture.keys--
                release.await()
                OpeningResult.Success("p1")
            }

            fixture.clickAt(0)
            testScheduler.runCurrent()
            fixture.clickAt(600)
            testScheduler.runCurrent()
            for (millis in 800L..1600L step 200L) {
                fixture.clickAt(millis)
                testScheduler.runCurrent()
            }

            assertEquals(4, fixture.keys)
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
            io.mockk.verify(exactly = 1) { fixture.messages.render(MessageKeys.OPEN_FAILED_REASON_ALREADY_OPENING, any()) }

            release.complete(Unit)
            testScheduler.runCurrent()
            fixture.clickAt(2500)
            testScheduler.runCurrent()

            assertEquals(3, fixture.keys)
            io.mockk.verify(exactly = 1) { fixture.messages.send(fixture.player, MessageKeys.OPEN_FAILED_REASON, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }

    @Test
    fun `held right-clicks with a key in the air open once`() = runTest {
        val keyService = mockk<KeyService>(relaxed = true)
        val openService = mockk<OpenService>(relaxed = true)
        var now = 0L
        val listener = CrateInteractListener(
            this,
            keyService,
            openService,
            mockk(relaxed = true),
            FakeDispatcher(),
            openClicks = OpenClickThrottle(windowMillis = 500L, clock = { now }),
        )
        val player = onlinePlayer()
        val item = mockk<ItemStack>(relaxed = true)
        every { item.clone() } returns item
        val event = mockk<PlayerInteractEvent>(relaxed = true)
        every { event.hand } returns EquipmentSlot.HAND
        every { event.action } returns Action.RIGHT_CLICK_AIR
        every { event.clickedBlock } returns null
        every { event.item } returns item
        every { event.player } returns player
        val crate = CrateDefinition(
            id = "demo",
            name = "Demo",
            keyDefinition = KeyDefinition("Key", emptyList(), Material.TRIPWIRE_HOOK, emptyList(), null, KeyProvider.Vanilla, null, false),
            prizes = emptyList(),
        )
        every { keyService.getCrateForKey(item) } returns crate
        coEvery { openService.openFromInteraction(player, crate, item) } returns OpeningResult.Success("p1")
        val messages = mockk<SlateMessages>(relaxed = true)
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages

        try {
            for (millis in 0L..1000L step 200L) {
                now = millis
                listener.onInteract(event)
                testScheduler.runCurrent()
            }

            io.mockk.verify(exactly = 6) { event.isCancelled = true }
            coVerify(exactly = 1) { openService.openFromInteraction(player, crate, item) }
            io.mockk.verify(exactly = 1) { messages.send(player, MessageKeys.OPEN_FAILED_REASON, any()) }
        } finally {
            unmockkObject(SlateAPI)
        }
    }
}
