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
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.Material
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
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
import so.alaz.slate.gui.GuiService
import so.alaz.slate.key.KeyService
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.opening.OpenService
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
        val event = mockk<BlockBreakEvent>(relaxed = true)
        every { event.block } returns block
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { anchorService.removeAnchor(location) } returns true

        listener.onBlockBreak(event)
        kotlinx.coroutines.yield()

        io.mockk.verify(exactly = 0) { event.isCancelled = true }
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

        listener.onBlockBreak(event)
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
        val event = mockk<BlockBreakEvent>(relaxed = true)
        every { event.block } returns block
        every { event.player } returns player
        every { anchorService.crateIdAtCached(location) } returns "demo"
        coEvery { anchorService.removeAnchor(location) } returns true

        listener.onBlockBreak(event)
        io.mockk.verify(exactly = 1) { event.isCancelled = true }
        coVerify(exactly = 0) { anchorService.removeAnchor(location) }

        listener.onBlockBreak(event)
        kotlinx.coroutines.yield()
        coVerify(exactly = 1) { anchorService.removeAnchor(location) }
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
}
