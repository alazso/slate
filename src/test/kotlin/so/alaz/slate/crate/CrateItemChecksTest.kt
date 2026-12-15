package so.alaz.slate.crate

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import so.alaz.slate.config.ConfigValidator
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.MissingItemPlaceholder
import so.alaz.slate.item.SlateCustomItems
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.platform.ErrorReports

class CrateItemChecksTest {
    private val tempDir = Files.createTempDirectory("slate-crate-item-checks-test")
    private val cratesDir = tempDir.resolve("crates").toFile().apply { mkdirs() }
    private val crateFile = cratesDir.resolve("alpha.yml")
    private val items = mockk<CustomItems>()
    private val records = CopyOnWriteArrayList<LogRecord>()
    private val reported = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun captureLog() {
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) {
                    records += record
                }

                override fun flush() = Unit

                override fun close() = Unit
            })
        }
        LogUtil.init(logger, ErrorReports().apply { install { source, _ -> reported += source } })
        SlateCustomItems.hold(items)
    }

    @AfterEach
    fun tearDown() {
        SlateCustomItems.hold(null)
        ItemFactory.failedAtLastCheck(emptySet())
        unmockkObject(MissingItemPlaceholder)
        LogUtil.init(Logger.getLogger("Slate"), ErrorReports().apply { clear() })
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun `a crate whose item plugin is still loading loads, waits without a warning and is checked once it has loaded`() {
        every { items.build("nexo:ruby_key") } returns CustomItems.Built(null, CustomItems.Built.Reason.NOT_READY)
        every { items.build("nexo:ruby") } returns CustomItems.Built(null, CustomItems.Built.Reason.NOT_READY)
        crateFile.writeText(nexoCrateYaml())
        val manager = manager()

        val summary = manager.reload()

        assertEquals(0, summary.filesFailed)
        assertNotNull(manager.byId("alpha"))
        assertEquals(2, manager.itemProblems("alpha").size)
        assertTrue(manager.itemProblems("alpha").all { it.waiting })
        assertEquals(emptyList<LogRecord>(), warnings())
        assertTrue(
            records.any { it.message == "Nexo is still loading its items; the items of the crates alpha are checked once it has loaded them" },
        ) { records.map { it.message }.toString() }

        every { items.build("nexo:ruby_key") } returns CustomItems.Built(mockk<ItemStack>(relaxed = true), null)
        every { items.build("nexo:ruby") } returns CustomItems.Built(mockk<ItemStack>(relaxed = true), null)

        assertEquals(emptySet<String>(), manager.recheckItems(CustomItemPlugin.ITEMSADDER))
        assertEquals(setOf("alpha"), manager.recheckItems(CustomItemPlugin.NEXO))
        assertEquals(emptyList<CrateItemProblem>(), manager.itemProblems("alpha"))
        assertEquals(emptyList<LogRecord>(), warnings())
    }

    @Test
    fun `a wrong id leaves the crate loaded and its warning names the file, the setting, the item and the reason`() {
        every { items.build("nexo:ruby_key") } returns CustomItems.Built(mockk<ItemStack>(relaxed = true), null)
        every { items.build("nexo:ruby") } returns CustomItems.Built(null, CustomItems.Built.Reason.UNKNOWN_ID)
        crateFile.writeText(nexoCrateYaml())
        val manager = manager()

        val summary = manager.reload()

        assertNotNull(manager.byId("alpha"))
        assertEquals(
            listOf(
                "[Config] ${crateFile.path} :: prizes.p1.items[0].itemId :: nexo:ruby was not built: " +
                    "Nexo has no item with that id (UNKNOWN_ID); menus show a placeholder in its place",
            ),
            warnings().map { it.message },
        )
        val warning = summary.cratePerFileResults[crateFile.path]?.warnings.orEmpty().single()
        assertEquals("prizes.p1.items[0].itemId", warning.keyPath)
        assertEquals(
            listOf(CrateItemProblem("prizes.p1.items[0].itemId", CustomItemReference.parse("nexo:ruby"), CustomItems.Built.Reason.UNKNOWN_ID)),
            manager.itemProblems("alpha"),
        )
    }

    @Test
    fun `an item plugin that fails every build leaves the crate loaded and each item is warned about once`() {
        every { items.build(any()) } returns CustomItems.Built(null, CustomItems.Built.Reason.FAILED)
        crateFile.writeText(nexoCrateYaml())
        val manager = manager()

        manager.reload()
        manager.recheckItems(CustomItemPlugin.NEXO)

        assertNotNull(manager.byId("alpha"))
        assertEquals(
            listOf(
                "[Config] ${crateFile.path} :: key.providerItemId :: nexo:ruby_key was not built: " +
                    "Nexo failed to build it (FAILED); menus show a placeholder in its place",
                "[Config] ${crateFile.path} :: prizes.p1.items[0].itemId :: nexo:ruby was not built: " +
                    "Nexo failed to build it (FAILED); menus show a placeholder in its place",
            ),
            warnings().map { it.message },
        )
    }

    @Test
    fun `an item plugin that throws from a build leaves the crate loaded with the item failed`() {
        every { items.build("nexo:ruby_key") } throws IllegalStateException("Nexo broke")
        every { items.build("nexo:ruby") } returns CustomItems.Built(mockk<ItemStack>(relaxed = true), null)
        crateFile.writeText(nexoCrateYaml())
        val manager = manager()

        val summary = manager.reload()

        assertEquals(0, summary.filesFailed)
        assertNotNull(manager.byId("alpha"))
        assertEquals(
            listOf(CrateItemProblem(CrateItemChecks.KEY_SETTING, CustomItemReference.parse("nexo:ruby_key"), CustomItems.Built.Reason.FAILED)),
            manager.itemProblems("alpha"),
        )
        assertEquals(1, warnings().size)
        assertEquals(listOf("hook.nexo"), reported.toList())
    }

    @Test
    fun `menus show an item that failed at the last check as the placeholder without building it until the next check`() {
        val placeholder = mockk<ItemStack>()
        val built = mockk<ItemStack>(relaxed = true)
        mockkObject(MissingItemPlaceholder)
        every { MissingItemPlaceholder.create(any(), any()) } returns placeholder
        every { items.build("nexo:ruby_key") } returns CustomItems.Built(built, null)
        every { items.build("nexo:ruby") } returns CustomItems.Built(null, CustomItems.Built.Reason.FAILED)
        crateFile.writeText(nexoCrateYaml())
        val manager = manager()
        val ruby = CustomItemReference.parse("nexo:ruby")
        manager.reload()
        verify(exactly = 1) { items.build("nexo:ruby") }

        repeat(3) { assertSame(placeholder, ItemFactory.buildVisual(ItemBuildRequest(customItem = ruby))) }

        verify(exactly = 1) { items.build("nexo:ruby") }
        verify(exactly = 3) { MissingItemPlaceholder.create(ruby, CustomItems.Built.Reason.FAILED) }

        every { items.build("nexo:ruby") } returns CustomItems.Built(built, null)
        manager.recheckItems(CustomItemPlugin.NEXO)

        assertNotSame(placeholder, ItemFactory.buildVisual(ItemBuildRequest(customItem = ruby)))
        verify(exactly = 3) { items.build("nexo:ruby") }
    }

    @Test
    fun `crates keyed by oraxen, mmoitems and headdatabase items load and check their key through custom items`() {
        val keys = listOf(
            Triple("oraxen", "ruby_key", "oraxen:ruby_key"),
            Triple("mmoitems", "MISCELLANEOUS:CRATE_KEY", "mmoitems:MISCELLANEOUS:CRATE_KEY"),
            Triple("hdb", "1234", "headdatabase:1234"),
        )
        every { items.build(any()) } returns CustomItems.Built(mockk<ItemStack>(relaxed = true), null)
        keys.forEach { (provider, id, _) -> cratesDir.resolve("$provider.yml").writeText(keyedCrateYaml(provider, id)) }
        val manager = manager()

        val summary = manager.reload()

        assertEquals(0, summary.filesFailed)
        assertEquals(KeyProvider.Oraxen, manager.byId("oraxen")?.keyDefinition?.provider)
        assertEquals(KeyProvider.MMOItems, manager.byId("mmoitems")?.keyDefinition?.provider)
        assertEquals(KeyProvider.HeadDatabase, manager.byId("hdb")?.keyDefinition?.provider)
        keys.forEach { (provider, _, reference) ->
            assertEquals(emptyList<CrateItemProblem>(), manager.itemProblems(provider), provider)
            verify { items.build(reference) }
        }
        assertEquals(emptyList<LogRecord>(), warnings())
    }

    @Test
    fun `an unknown oraxen, mmoitems or headdatabase key id is warned about with the reason`() {
        every { items.build(any()) } returns CustomItems.Built(null, CustomItems.Built.Reason.UNKNOWN_ID)
        cratesDir.resolve("oraxen.yml").writeText(keyedCrateYaml("oraxen", "ruby_key"))
        cratesDir.resolve("mmoitems.yml").writeText(keyedCrateYaml("mmoitems", "MISCELLANEOUS:CRATE_KEY"))
        cratesDir.resolve("hdb.yml").writeText(keyedCrateYaml("hdb", "1234"))
        val manager = manager()

        manager.reload()

        assertEquals(
            listOf(
                "[Config] ${cratesDir.resolve("hdb.yml").path} :: key.providerItemId :: headdatabase:1234 was not built: " +
                    "HeadDatabase has no item with that id (UNKNOWN_ID); menus show a placeholder in its place",
                "[Config] ${cratesDir.resolve("mmoitems.yml").path} :: key.providerItemId :: " +
                    "mmoitems:MISCELLANEOUS:CRATE_KEY was not built: " +
                    "MMOItems has no item with that id (UNKNOWN_ID); menus show a placeholder in its place",
                "[Config] ${cratesDir.resolve("oraxen.yml").path} :: key.providerItemId :: oraxen:ruby_key was not built: " +
                    "Oraxen has no item with that id (UNKNOWN_ID); menus show a placeholder in its place",
            ),
            warnings().map { it.message }.sorted(),
        )
        listOf("oraxen", "mmoitems", "hdb").forEach { id -> assertNotNull(manager.byId(id), id) }
    }

    private fun keyedCrateYaml(provider: String, providerItemId: String): String = """
        config-version: 1
        name: Keyed
        key:
          material: TRIPWIRE_HOOK
          provider: $provider
          providerItemId: "$providerItemId"
        prizes:
          p1:
            weight: 1
            messages:
              - "<green>ok</green>"
    """.trimIndent() + "\n"

    private fun manager(): CrateManager {
        val plugin = mockk<JavaPlugin>()
        every { plugin.dataFolder } returns tempDir.toFile()
        every { plugin.logger } returns Logger.getAnonymousLogger()
        return CrateManager(plugin, ConfigValidator()) { PluginConfig() }
    }

    private fun warnings(): List<LogRecord> = records.filter { it.level == Level.WARNING }

    private fun nexoCrateYaml(): String = """
        config-version: 1
        name: Alpha
        key:
          material: TRIPWIRE_HOOK
          provider: nexo
          providerItemId: ruby_key
        prizes:
          p1:
            weight: 1
            items:
              - itemId: nexo:ruby
                amount: 1
    """.trimIndent() + "\n"
}
