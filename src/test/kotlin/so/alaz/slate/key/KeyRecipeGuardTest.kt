package so.alaz.slate.key

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.papermc.paper.persistence.PersistentDataContainerView
import java.util.logging.Logger
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.block.Block
import org.bukkit.block.Crafter
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.Listener
import org.bukkit.event.block.CrafterCraftEvent
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.inventory.PrepareItemCraftEvent
import org.bukkit.event.inventory.PrepareSmithingEvent
import org.bukkit.event.inventory.SmithItemEvent
import org.bukkit.inventory.CraftingInventory
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ShapelessRecipe
import org.bukkit.inventory.SmithingInventory
import org.bukkit.inventory.SmithingTransformRecipe
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.SlateKeys
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.PdcKey
import so.alaz.taffy.platform.RecipeGuard

class KeyRecipeGuardTest {
    private val registered = mutableListOf<Listener>()
    private lateinit var plugin: Plugin
    private lateinit var crateIdTag: NamespacedKey

    @BeforeEach
    fun setUp() {
        ensureSlateKeysInitialized()
        crateIdTag = SlateKeys.KEY_CRATE_ID
        val pluginManager = mockk<PluginManager>()
        val server = mockk<Server>()
        plugin = mockk<Plugin>(relaxed = true)
        every { plugin.server } returns server
        every { plugin.logger } returns Logger.getAnonymousLogger()
        every { server.pluginManager } returns pluginManager
        every { pluginManager.registerEvents(any(), plugin) } answers { registered += firstArg<Listener>() }
    }

    @Test
    fun `the predicate accepts a stack carrying the crate id tag and refuses one without it`() {
        val isKey = KeyRecipeGuard.carriesCrateId(PdcKey(crateIdTag, PersistentDataType.STRING))

        assertTrue(isKey.test(stack(tagged = true)))
        assertFalse(isKey.test(stack(tagged = false)))
    }

    @Test
    fun `the predicate reads the tag through the key it is given`() {
        val other = NamespacedKey("otherplugin", "crate_id")
        val view = mockk<PersistentDataContainerView>()
        every { view.has(other) } returns true
        every { view.has(crateIdTag) } returns false
        val item = mockk<ItemStack> { every { persistentDataContainer } returns view }

        assertFalse(KeyRecipeGuard.carriesCrateId(PdcKey(crateIdTag, PersistentDataType.STRING)).test(item))
        assertTrue(KeyRecipeGuard.carriesCrateId(PdcKey(other, PersistentDataType.STRING)).test(item))
    }

    @Test
    fun `protect registers listeners for the crafting grid, the crafter and the smithing table`() {
        val guard = KeyRecipeGuard.protect(plugin, ErrorReports())

        assertEquals(setOf(RecipeGuard.Station.SMITHING), KeyRecipeGuard.STATIONS)
        assertEquals(2, registered.size)
        val handled = registered.flatMap(::handlers).map { it.parameterTypes[0] }.toSet()
        assertEquals(
            setOf(
                PrepareItemCraftEvent::class.java,
                CraftItemEvent::class.java,
                CrafterCraftEvent::class.java,
                PrepareSmithingEvent::class.java,
                SmithItemEvent::class.java,
            ),
            handled,
        )
        guard.close()
    }

    @Test
    fun `a key in the crafting grid gets no result from a minecraft recipe`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val grid = craftingGrid(minecraftShapeless("trapped_chest"), stack(tagged = true), null)

        dispatch(PrepareItemCraftEvent(grid, view(grid), false))

        verify { grid.result = null }
    }

    @Test
    fun `a plain tripwire hook in the crafting grid still crafts`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val grid = craftingGrid(minecraftShapeless("trapped_chest"), stack(tagged = false), null)

        dispatch(PrepareItemCraftEvent(grid, view(grid), false))

        verify(exactly = 0) { grid.result = any() }
    }

    @Test
    fun `a key in the crafting grid still crafts a recipe of another plugin`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val recipe = mockk<ShapelessRecipe>(relaxed = true)
        every { recipe.key } returns NamespacedKey("otherplugin", "key_upgrade")
        val grid = craftingGrid(recipe, stack(tagged = true))

        dispatch(PrepareItemCraftEvent(grid, view(grid), false))

        verify(exactly = 0) { grid.result = any() }
    }

    @Test
    fun `a key in a crafter does not craft a minecraft recipe`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val crafted = crafterCraft(stack(tagged = true))

        dispatch(crafted)

        assertTrue(crafted.isCancelled)
    }

    @Test
    fun `a plain tripwire hook in a crafter still crafts`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val crafted = crafterCraft(stack(tagged = false))

        dispatch(crafted)

        assertFalse(crafted.isCancelled)
    }

    @Test
    fun `a key on the smithing table gets no result from a minecraft recipe`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val prepared = smithing(stack(tagged = true))

        dispatch(prepared)

        assertNull(prepared.result)
    }

    @Test
    fun `a plain item on the smithing table still gets its result`() {
        KeyRecipeGuard.protect(plugin, ErrorReports())
        val prepared = smithing(stack(tagged = false))

        dispatch(prepared)

        assertNotNull(prepared.result)
    }

    @Test
    fun `a closed guard leaves a key in the crafting grid alone`() {
        KeyRecipeGuard.protect(plugin, ErrorReports()).close()
        val grid = craftingGrid(minecraftShapeless("trapped_chest"), stack(tagged = true))

        dispatch(PrepareItemCraftEvent(grid, view(grid), false))

        verify(exactly = 0) { grid.result = any() }
    }

    private fun stack(tagged: Boolean): ItemStack {
        val view = mockk<PersistentDataContainerView>()
        every { view.has(any<NamespacedKey>()) } answers { tagged && firstArg<NamespacedKey>() == crateIdTag }
        return mockk {
            every { isEmpty } returns false
            every { persistentDataContainer } returns view
        }
    }

    private fun minecraftShapeless(name: String): ShapelessRecipe {
        val recipe = mockk<ShapelessRecipe>(relaxed = true)
        every { recipe.key } returns NamespacedKey.minecraft(name)
        every { recipe.choiceList } returns emptyList()
        return recipe
    }

    private fun craftingGrid(recipe: ShapelessRecipe, vararg matrix: ItemStack?): CraftingInventory {
        val grid = mockk<CraftingInventory>(relaxed = true)
        every { grid.recipe } returns recipe
        every { grid.matrix } returns arrayOf(*matrix)
        return grid
    }

    private fun crafterCraft(input: ItemStack): CrafterCraftEvent {
        val block = mockk<Block>()
        val crafter = mockk<Crafter>()
        val contents = mockk<Inventory>()
        every { block.getState(false) } returns crafter
        every { crafter.inventory } returns contents
        every { contents.contents } returns arrayOf(input, null)
        return CrafterCraftEvent(block, minecraftShapeless("trapped_chest"), mockk(relaxed = true))
    }

    private fun smithing(equipment: ItemStack): PrepareSmithingEvent {
        val recipe = mockk<SmithingTransformRecipe>(relaxed = true)
        every { recipe.key } returns NamespacedKey.minecraft("netherite_sword_smithing")
        val table = mockk<SmithingInventory>(relaxed = true)
        every { table.recipe } returns recipe
        every { table.inputTemplate } returns null
        every { table.inputEquipment } returns equipment
        every { table.inputMineral } returns null
        return PrepareSmithingEvent(view(table), mockk(relaxed = true))
    }

    private fun view(top: Inventory): InventoryView = mockk(relaxed = true) {
        every { topInventory } returns top
    }

    /** Calls each registered handler whose event class takes [event], through the executor Paper builds for it. */
    private fun dispatch(event: Event) {
        for (listener in registered) {
            for (method in handlers(listener)) {
                val type = method.parameterTypes[0]
                if (type.isInstance(event)) {
                    EventExecutor.create(method, type.asSubclass(Event::class.java)).execute(listener, event)
                }
            }
        }
    }

    private fun handlers(listener: Listener) =
        listener.javaClass.declaredMethods.filter { it.isAnnotationPresent(EventHandler::class.java) }

    private fun ensureSlateKeysInitialized() {
        if (runCatching { SlateKeys.KEY_CRATE_ID }.isSuccess) return
        val owner = mockk<Plugin>()
        every { owner.name } returns "slatetest"
        every { owner.namespace() } returns "slatetest"
        runCatching { SlateKeys.init(owner) }
        check(runCatching { SlateKeys.KEY_CRATE_ID }.isSuccess) { "SlateKeys must be initialized for key tests" }
    }
}
