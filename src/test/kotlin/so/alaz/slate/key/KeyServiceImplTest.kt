package so.alaz.slate.key

import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.slate.SlateKeys
import so.alaz.slate.config.InventoryFull
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.CrateManager
import so.alaz.slate.crate.CratePlaceholderResolver
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.crate.CrateType
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.Prize
import so.alaz.slate.crate.CrateConfigException
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.ItemBuildOutcome
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.message.SlateText
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.platform.EntityUnavailableException
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

class KeyServiceImplTest {
    @Test
    fun `key tag resolves crate`() {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        every { crateManager.byId(crate.id) } returns crate

        val item = mockKeyItem(crate, amount = 2)

        val resolved = service.getCrateForKey(item)
        assertNotNull(resolved)
        assertEquals(crate.id, resolved!!.id)
        assertTrue(service.isKey(item))
    }

    @Test
    fun `key still resolves after the crate key look changes`() {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        every { crateManager.byId(crate.id) } returns crate

        val item = mockKeyItem(
            crate,
            amount = 2,
            lore = listOf(SlateText.owner("<gray>Different lore</gray>")),
            displayName = SlateText.owner("<red>Old name</red>"),
            material = Material.STICK,
        )

        assertEquals(crate.id, service.getCrateForKey(item)?.id)
    }

    @Test
    fun `key for a crate that no longer exists resolves to nothing`() {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        every { crateManager.byId(crate.id) } returns null
        every { crateManager.all() } returns emptyList()

        val item = mockKeyItem(crate, amount = 1)

        assertNull(service.getCrateForKey(item))
        assertTrue(service.isKey(item))
    }

    @Test
    fun `crazycrates key resolves the crate with the same file name`() {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        every { crateManager.byId("Strict") } returns null
        every { crateManager.all() } returns listOf(crate)

        val item = mockCrazyCratesKeyItem("Strict.yml")

        assertEquals(crate.id, service.getCrateForKey(item)?.id)
        assertTrue(service.isKey(item))
    }

    @Test
    fun `crazycrates key is ignored while crazycrates is enabled`() {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        every { crateManager.byId(any()) } returns crate
        every { crateManager.all() } returns listOf(crate)

        mockkStatic(Bukkit::class)
        try {
            every { Bukkit.getPluginManager().isPluginEnabled("CrazyCrates") } returns true
            val item = mockCrazyCratesKeyItem("strict")

            assertNull(service.getCrateForKey(item))
            assertFalse(service.isKey(item))
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `item without a key tag is not a key`() {
        ensureSlateKeysInitialized()
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())

        val item = mockCrazyCratesKeyItem(null)

        assertNull(service.getCrateForKey(item))
        assertFalse(service.isKey(item))
    }

    @Test
    fun `virtual consume delegates to atomic storage`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate(requiredKeys = 3)
        val crateManager = mockk<CrateManager>(relaxed = true)
        val storage = mockk<StorageService>()
        val service = KeyServiceImpl(crateManager, storage, FakeDispatcher())
        val player = mockk<Player>(relaxed = true)
        val playerId = UUID.randomUUID()
        every { player.uniqueId } returns playerId
        coEvery { storage.tryConsumeVirtualKeys(playerId, crate.id, crate.requiredKeys) } returns true

        val consumed = service.consumeKey(player, crate, KeyType.Virtual)

        assertTrue(consumed)
        verify(exactly = 0) { player.inventory }
    }

    @Test
    fun `virtual take delegates to one relative storage take`() = runTest {
        val storage = mockk<StorageService>()
        val service = KeyServiceImpl(mockk<CrateManager>(), storage, FakeDispatcher())
        val playerId = UUID.randomUUID()
        coEvery { storage.takeVirtualKeys(playerId, "legendary", 4) } just Runs

        service.takeVirtualKeys(playerId, "legendary", 4)

        coVerify(exactly = 1) { storage.takeVirtualKeys(playerId, "legendary", 4) }
        confirmVerified(storage)
    }

    @Test
    fun `physical hasKey counts matching stacks against requiredKeys on the player's thread`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate(requiredKeys = 3)
        val crateManager = mockk<CrateManager>()
        val storage = mockk<StorageService>(relaxed = true)
        val dispatcher = FakeDispatcher()
        val service = KeyServiceImpl(crateManager, storage, dispatcher)
        every { crateManager.byId(crate.id) } returns crate

        val first = mockKeyItem(crate, amount = 1)
        val second = mockKeyItem(crate, amount = 2)

        val player = onlinePlayer()
        every { player.inventory.contents } returns arrayOf(first, second)

        try {
            assertTrue(service.hasKey(player, crate, KeyType.Physical))
            assertEquals(listOf(ThreadTag.entity(player.uniqueId)), dispatcher.tags())
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `every physical key change runs on the player's thread`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate(requiredKeys = 1)
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        val dispatcher = FakeDispatcher()
        val service = KeyServiceImpl(crateManager, mockk<StorageService>(relaxed = true), dispatcher)
        val player = onlinePlayer()
        every { player.inventory.contents } answers { arrayOf(mockKeyItem(crate, amount = 2)) }

        try {
            assertTrue(service.consumeKey(player, crate, KeyType.Physical))
            assertEquals(1, service.takePhysicalKeys(player, crate, 1))
            assertEquals(2, service.resetPhysicalKeys(player, crate))

            assertEquals(List(3) { ThreadTag.entity(player.uniqueId) }, dispatcher.tags())
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical key change the player's thread refuses throws and leaves the inventory alone`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate(requiredKeys = 1)
        val crateManager = mockk<CrateManager>()
        every { crateManager.byId(crate.id) } returns crate
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val service = KeyServiceImpl(crateManager, mockk<StorageService>(relaxed = true), dispatcher)
        val player = onlinePlayer()

        try {
            val consume = runCatching { service.consumeKey(player, crate, KeyType.Physical) }.exceptionOrNull()
            val count = runCatching { service.countKeys(player, crate, KeyType.Physical) }.exceptionOrNull()

            assertTrue(consume is EntityUnavailableException, "consume failed with $consume")
            assertTrue(count is EntityUnavailableException, "count failed with $count")

            verify(exactly = 0) { player.inventory }
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical key give runs on the player's thread`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val dispatcher = FakeDispatcher()
        val service = KeyServiceImpl(mockk<CrateManager>(), mockk<StorageService>(relaxed = true), dispatcher)
        val player = onlinePlayer()
        val key = mockk<ItemStack>(relaxed = true)
        every { key.type } returns Material.TRIPWIRE_HOOK
        every { player.inventory.addItem(*anyVararg()) } returns hashMapOf()
        mockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
        every { Material.TRIPWIRE_HOOK.maxStackSize } returns 64
        every { KeyItems.mint(crate, any()) } returns key
        every { PhysicalKeyUtil.markAsKey(key, crate) } returns key

        try {
            dispatcher.hold()
            val giving = async { service.givePhysicalKeys(player, crate, 3) }
            testScheduler.runCurrent()

            assertEquals(1, dispatcher.held())
            verify(exactly = 0) { player.inventory }
            verify(exactly = 0) { KeyItems.mint(any(), any()) }

            dispatcher.runHeld()

            assertEquals(3, giving.await())
            verify(exactly = 1) { player.inventory.addItem(key) }
            assertEquals(listOf(ThreadTag.entity(player.uniqueId)), dispatcher.tags())
        } finally {
            unmockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical key delivery drops what does not fit at the player's feet or leaves it for virtual keys`() = runTest {
        ensureSlateKeysInitialized()
        val crate = strictCrate()
        val service = KeyServiceImpl(mockk<CrateManager>(), mockk<StorageService>(relaxed = true), FakeDispatcher())
        val player = onlinePlayer()
        val key = mockk<ItemStack>(relaxed = true)
        every { key.type } returns Material.TRIPWIRE_HOOK
        val left = mockk<ItemStack>(relaxed = true)
        every { left.amount } returns 2
        every { player.inventory.addItem(*anyVararg()) } returns hashMapOf(0 to left)
        mockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
        every { Material.TRIPWIRE_HOOK.maxStackSize } returns 64
        every { KeyItems.mint(crate, any()) } returns key
        every { PhysicalKeyUtil.markAsKey(key, crate) } returns key
        val feet = mockk<Location> {
            every { blockX } returns 10
            every { blockY } returns 64
            every { blockZ } returns -3
        }
        every { player.location } returns feet
        every { player.world.name } returns "world"

        try {
            assertEquals(
                PhysicalKeyDelivery(given = 3, dropped = 2, virtual = 0, droppedAt = KeyDropLocation("world", 10, 64, -3)),
                service.deliverPhysicalKeys(player, crate, 5, InventoryFull.DROP),
            )
            verify(exactly = 1) { player.world.dropItem(feet, left) }
            verify(exactly = 1) { player.saveData() }

            assertEquals(
                PhysicalKeyDelivery(given = 3, dropped = 0, virtual = 2),
                service.deliverPhysicalKeys(player, crate, 5, InventoryFull.VIRTUAL),
            )
            verify(exactly = 1) { player.world.dropItem(any(), any()) }
            verify(exactly = 2) { player.saveData() }
        } finally {
            unmockkObject(KeyItems, PhysicalKeyUtil, Material.TRIPWIRE_HOOK)
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical key delivery whose key cannot be built changes nothing`() = runTest {
        val crate = strictCrate()
        val service = KeyServiceImpl(mockk<CrateManager>(), mockk<StorageService>(relaxed = true), FakeDispatcher())
        val player = onlinePlayer()
        mockkObject(KeyItems)
        every { KeyItems.mint(crate, any()) } throws CrateConfigException("no key item")

        try {
            assertThrows<CrateConfigException> { service.deliverPhysicalKeys(player, crate, 2, InventoryFull.DROP) }
            verify(exactly = 0) { player.inventory }
            verify(exactly = 0) { player.saveData() }
        } finally {
            unmockkObject(KeyItems)
            unmockkStatic(Bukkit::class)
        }
    }

    @Test
    fun `a physical key give the player's thread refuses throws and gives nothing`() = runTest {
        val crate = strictCrate()
        val dispatcher = FakeDispatcher()
        dispatcher.refuse()
        val service = KeyServiceImpl(mockk<CrateManager>(), mockk<StorageService>(relaxed = true), dispatcher)
        val player = onlinePlayer()

        try {
            val give = runCatching { service.givePhysicalKeys(player, crate, 2) }.exceptionOrNull()

            assertTrue(give is EntityUnavailableException, "give failed with $give")
            verify(exactly = 0) { player.inventory }
            assertEquals(listOf(ThreadTag.entity(player.uniqueId)), dispatcher.tags())
        } finally {
            unmockkStatic(Bukkit::class)
        }
    }

    /** A player that [Bukkit.getPlayer] finds online under its id, with [Bukkit] mocked until the caller unmocks it. */
    private fun onlinePlayer(): Player {
        val player = mockk<Player>(relaxed = true)
        val id = UUID.randomUUID()
        every { player.uniqueId } returns id
        mockkStatic(Bukkit::class)
        every { Bukkit.getPlayer(id) } returns player
        return player
    }

    @Test
    fun `provider-backed physical keys request glowing overlay`() {
        val crate = strictCrate(provider = KeyProvider.Nexo, providerItemId = "slate:key")
        val item = mockk<ItemStack>(relaxed = true)
        val request = slot<ItemBuildRequest>()

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(capture(request)) } returns ItemBuildOutcome(item)

            val minted = KeyItems.mint(crate, 2)

            assertEquals(item, minted)
            assertEquals(CustomItemReference(CustomItemPlugin.NEXO, "slate:key"), request.captured.customItem)
            assertNull(request.captured.material)
            assertEquals(2, request.captured.amount)
            assertEquals(true, request.captured.overlay.glint)
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `a key whose plugin is off is not minted and the reason names the setting, the id and the reason`() {
        val crate = strictCrate(provider = KeyProvider.ItemsAdder, providerItemId = "itemsadder:keys/strict_key")

        val refused = assertThrows<CrateConfigException> { KeyItems.mint(crate, 1) }

        assertEquals(
            "key.providerItemId of crate '${crate.id}': itemsadder:keys/strict_key was not built: " +
                "ItemsAdder is not installed, not enabled or not visible to Slate (PLUGIN_OFF)",
            refused.message,
        )
    }

    @Test
    fun `a key whose plugin is still loading its items is not minted and names the plugin`() {
        val crate = strictCrate(provider = KeyProvider.Nexo, providerItemId = "slate:key")

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(any()) } returns
                ItemBuildOutcome(null, CustomItems.Built.Reason.NOT_READY)

            val loading = assertThrows<ItemPluginLoadingException> { KeyItems.mint(crate, 1) }

            assertEquals(CustomItemPlugin.NEXO, loading.plugin)
            assertEquals(
                "key.providerItemId of crate '${crate.id}': nexo:slate:key was not built: " +
                    "Nexo is still loading its items (NOT_READY)",
                loading.message,
            )
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `a key whose plugin has no item with its id is not minted and is not held`() {
        val crate = strictCrate(provider = KeyProvider.Nexo, providerItemId = "slate:key")

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(any()) } returns
                ItemBuildOutcome(null, CustomItems.Built.Reason.UNKNOWN_ID)

            val refused = assertThrows<CrateConfigException> { KeyItems.mint(crate, 1) }

            assertFalse(refused is ItemPluginLoadingException)
            assertEquals(
                "key.providerItemId of crate '${crate.id}': nexo:slate:key was not built: " +
                    "Nexo has no item with that id (UNKNOWN_ID)",
                refused.message,
            )
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `a craftengine key id without a namespace is not minted`() {
        val crate = strictCrate(provider = KeyProvider.CraftEngine, providerItemId = "topaz")

        val refused = assertThrows<CrateConfigException> { KeyItems.mint(crate, 1) }

        assertTrue(refused.message!!.contains("craftengine:<namespace>:<id>"), refused.message)
    }

    @Test
    fun `itemsadder physical keys resolve through shared item factory`() {
        val crate = strictCrate(provider = KeyProvider.ItemsAdder, providerItemId = "itemsadder:keys/strict_key")
        val item = mockk<ItemStack>(relaxed = true)
        val request = slot<ItemBuildRequest>()

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(capture(request)) } returns ItemBuildOutcome(item)

            val minted = KeyItems.mint(crate, 2)

            assertEquals(item, minted)
            assertEquals("itemsadder:keys/strict_key", request.captured.customItem?.text)
            assertEquals(2, request.captured.amount)
            assertEquals(true, request.captured.overlay.glint)
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `oraxen, mmoitems and headdatabase physical keys are built through custom items`() {
        val keys = listOf(
            Triple(KeyProvider.Oraxen, "ruby_key", CustomItemReference(CustomItemPlugin.ORAXEN, "ruby_key")),
            Triple(
                KeyProvider.MMOItems,
                "MISCELLANEOUS:CRATE_KEY",
                CustomItemReference(CustomItemPlugin.MMOITEMS, "MISCELLANEOUS:CRATE_KEY"),
            ),
            Triple(KeyProvider.HeadDatabase, "hdb:1234", CustomItemReference(CustomItemPlugin.HEADDATABASE, "1234")),
        )
        val item = mockk<ItemStack>(relaxed = true)
        val requests = mutableListOf<ItemBuildRequest>()

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(capture(requests)) } returns ItemBuildOutcome(item)

            keys.forEach { (provider, id, _) ->
                assertEquals(item, KeyItems.mint(strictCrate(provider = provider, providerItemId = id), 3))
            }

            assertEquals(keys.map { it.third }, requests.map { it.customItem })
            requests.forEach { request ->
                assertNull(request.material)
                assertEquals(3, request.amount)
            }
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `an oraxen, mmoitems or headdatabase key whose item is not built names the plugin and the reason`() {
        val crate = strictCrate(provider = KeyProvider.HeadDatabase, providerItemId = "1234")

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(any()) } returns
                ItemBuildOutcome(null, CustomItems.Built.Reason.UNKNOWN_ID)

            val refused = assertThrows<CrateConfigException> { KeyItems.mint(crate, 1) }

            assertEquals(
                "key.providerItemId of crate '${crate.id}': headdatabase:1234 was not built: " +
                    "HeadDatabase has no item with that id (UNKNOWN_ID)",
                refused.message,
            )
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    @Test
    fun `an oraxen, mmoitems or headdatabase key opens by its crate tag`() {
        ensureSlateKeysInitialized()
        listOf(KeyProvider.Oraxen, KeyProvider.MMOItems, KeyProvider.HeadDatabase).forEach { provider ->
            val crate = strictCrate(provider = provider, providerItemId = "MISCELLANEOUS:CRATE_KEY")
            val crateManager = mockk<CrateManager>()
            val service = KeyServiceImpl(crateManager, mockk<StorageService>(relaxed = true), FakeDispatcher())
            every { crateManager.byId(crate.id) } returns crate

            val item = mockKeyItem(crate, amount = 1, material = Material.PLAYER_HEAD)

            assertEquals(crate.id, service.getCrateForKey(item)?.id, provider.name)
        }
    }

    @Test
    fun `physical key overlays resolve crate placeholders`() {
        val crate = strictCrate(provider = KeyProvider.ItemsAdder, providerItemId = "itemsadder:keys/strict_key").copy(
            name = "<gold>Astral Reliquary</gold>",
            keyDefinition = strictCrate(provider = KeyProvider.ItemsAdder, providerItemId = "itemsadder:keys/strict_key").keyDefinition.copy(
                name = "<yellow>{crate_name} Key</yellow>",
                lore = listOf("<gray>Open {crate_name}</gray>"),
            ),
        )
        val item = mockk<ItemStack>(relaxed = true)
        val request = slot<ItemBuildRequest>()

        mockkObject(ItemFactory)
        try {
            every { ItemFactory.buildOutcome(capture(request)) } returns ItemBuildOutcome(item)

            KeyItems.mint(crate, 1)

            assertEquals(
                CratePlaceholderResolver.render(crate.keyDefinition.name, crate),
                request.captured.overlay.name,
            )
            assertEquals(
                CratePlaceholderResolver.renderLore(crate.keyDefinition.lore, crate),
                request.captured.overlay.lore,
            )
        } finally {
            unmockkObject(ItemFactory)
        }
    }

    private fun ensureSlateKeysInitialized() {
        val ready = runCatching { SlateKeys.KEY_CRATE_ID }.isSuccess
        if (!ready) {
            val plugin = mockk<Plugin>()
            every { plugin.name } returns "slatetest"
            every { plugin.namespace() } returns "slatetest"
            runCatching { SlateKeys.init(plugin) }
            check(runCatching { SlateKeys.KEY_CRATE_ID }.isSuccess) {
                "SlateKeys must be initialized for key tests"
            }
        }
    }

    private fun mockKeyItem(
        crate: CrateDefinition,
        amount: Int,
        lore: List<net.kyori.adventure.text.Component>? = null,
        displayName: net.kyori.adventure.text.Component? = null,
        material: Material? = null,
    ): ItemStack {
        val item = mockk<ItemStack>(relaxed = true)
        val meta = mockk<ItemMeta>(relaxed = true)
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        val effectiveLore = lore ?: CratePlaceholderResolver.renderLore(crate.keyDefinition.lore, crate).map { SlateText.owner(it) }

        every { item.type } returns (material ?: crate.keyDefinition.material)
        every { item.amount } returns amount
        every { item.itemMeta } returns meta
        every { meta.persistentDataContainer } returns pdc
        every { meta.displayName() } returns (displayName ?: SlateText.owner(CratePlaceholderResolver.render(crate.keyDefinition.name, crate)))
        every { meta.lore() } returns effectiveLore
        every { meta.customModelData } returns crate.keyDefinition.customModelData.first().toInt()

        every { pdc.get(any(), any<PersistentDataType<*, *>>()) } answers {
            when (firstArg<org.bukkit.NamespacedKey>().key) {
                "is_key" -> 1.toByte()
                "crate_id" -> crate.id
                "custom_item_id" -> crate.keyDefinition.customItemId
                else -> null
            }
        }

        return item
    }

    private fun mockCrazyCratesKeyItem(crateName: String?): ItemStack {
        val item = mockk<ItemStack>(relaxed = true)
        val meta = mockk<ItemMeta>(relaxed = true)
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        every { item.itemMeta } returns meta
        every { meta.persistentDataContainer } returns pdc
        every { pdc.has(any<org.bukkit.NamespacedKey>(), any<PersistentDataType<*, *>>()) } answers {
            val key = firstArg<org.bukkit.NamespacedKey>()
            crateName != null && key.namespace == "crazycrates" && key.key == "crazycrates_crate_key"
        }
        every { pdc.get(any<org.bukkit.NamespacedKey>(), any<PersistentDataType<*, *>>()) } answers {
            val key = firstArg<org.bukkit.NamespacedKey>()
            if (key.namespace == "crazycrates" && key.key == "crazycrates_crate_key") crateName else null
        }
        return item
    }

    private fun strictCrate(
        requiredKeys: Int = 1,
        provider: KeyProvider = KeyProvider.Vanilla,
        providerItemId: String? = null,
    ) = CrateDefinition(
        id = "strict",
        name = "Strict",
        type = CrateType.Unknown,
        requiredKeys = requiredKeys,
        keyDefinition = KeyDefinition(
            name = "<yellow>Strict Key</yellow>",
            lore = listOf("<gray>One true key</gray>"),
            material = Material.TRIPWIRE_HOOK,
            customModelData = listOf(1200f),
            customItemId = "minecraft:tripwire_hook",
            provider = provider,
            providerItemId = providerItemId,
            glowing = true,
        ),
        prizes = listOf(
            Prize(
                id = "p1",
                name = "Prize",
                tier = null,
                weight = 1,
                broadcast = false,
                broadcastMessage = "",
                items = emptyList(),
                commands = emptyList(),
                messages = emptyList(),
            ),
        ),
    )

}
