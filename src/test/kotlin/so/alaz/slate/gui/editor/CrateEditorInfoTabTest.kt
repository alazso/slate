package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Path
import java.util.logging.Logger
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ItemType
import org.bukkit.inventory.meta.ItemMeta
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.config.PluginConfig
import so.alaz.slate.crate.CrateDefinition
import so.alaz.slate.crate.KeyDefinition
import so.alaz.slate.crate.KeyProvider
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.message.fakePlaceholderApi
import so.alaz.taffy.platform.Text

class CrateEditorInfoTabTest {
    @TempDir
    lateinit var dataFolder: Path

    private val plain = PlainTextComponentSerializer.plainText()

    /** The name and lore of each tile, as plain text, in the order the tiles were made. */
    private val tiles = mutableListOf<Pair<String, List<String>>>()

    /** The materials of the Info and Preview tab tiles. */
    private val materials = listOf(
        Material.TOTEM_OF_UNDYING,
        Material.CLOCK,
        Material.COMPARATOR,
        Material.STRUCTURE_VOID,
        Material.COMMAND_BLOCK,
        Material.SPYGLASS,
        Material.PAPER,
    )

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        materials.forEach { unmockkObject(it) }
    }

    @Test
    fun `the info tab shows each setting only crate set changes with the command that sets it`() {
        val gui = editor()

        render(gui, "renderInfoTab")

        val paths = listOf(
            "pity.enabled",
            "pity.opens-required",
            "pity.guaranteed-tier",
            "seasonal.windows",
            "selection.mode",
            "selection.structure",
            "selection.allow-empty",
            "selection.empty-weight",
        )
        assertEquals(paths.map { listOf("Set with /sla crate set vote $it [value]") }, tiles.take(paths.size).map { it.second })
        assertEquals(
            listOf(
                "Pity: false",
                "Pity Opens: 0",
                "Pity Tier: none",
                "Seasonal Windows: none",
                "Selection Mode: weighted",
                "Selection Structure: flat",
                "Allow Empty: false",
                "Empty Weight: 0",
            ),
            tiles.take(paths.size).map { it.first },
        )
        val (name, lore) = tiles.last()
        assertEquals("Set by command", name)
        assertEquals("Set them with /sla crate set vote [path] [value]", lore[2])
    }

    @Test
    fun `the preview tab names the command that sets each preview setting`() {
        val gui = editor()

        render(gui, "renderPreviewTab")

        assertEquals(
            listOf("preview.enabled", "preview.rows", "preview.content-slots", "preview.show-chances", "preview.show-tiers")
                .map { listOf("Set with /sla crate set vote $it [value]") },
            tiles.map { it.second },
        )
    }

    private fun editor(): CrateEditorGui {
        val messages = load(fakePlaceholderApi(Logger.getAnonymousLogger(), emptyMap()))
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        materials.forEach(::recordTiles)
        return CrateEditorGui(crate())
    }

    /** Makes an item of [material] constructible without a server, recording the name and lore each tile sets. */
    private fun recordTiles(material: Material) {
        val itemType = mockk<ItemType>()
        every { itemType.createItemStack(any()) } answers {
            val meta = mockk<ItemMeta>(relaxed = true)
            var name = ""
            every { meta.displayName(any<Component>()) } answers { name = plain.serialize(firstArg<Component>()) }
            every { meta.lore(any<List<Component>>()) } answers {
                tiles += name to firstArg<List<Component>>().map(plain::serialize)
            }
            mockk<ItemStack>(relaxed = true) { every { itemMeta } returns meta }
        }
        mockkObject(material)
        every { material.asItemType() } returns itemType
    }

    private fun render(gui: CrateEditorGui, tab: String) {
        CrateEditorGui::class.java.getDeclaredMethod(tab, CrateDefinition::class.java)
            .apply { isAccessible = true }
            .invoke(gui, crate())
    }

    private fun load(text: Text): SlateMessages =
        SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            Logger.getAnonymousLogger(),
            text,
            { PluginConfig() },
        ) { _, task -> task() }

    private fun crate(): CrateDefinition =
        CrateDefinition(
            id = "vote",
            name = "Vote",
            keyDefinition = KeyDefinition(
                name = "Vote Key",
                lore = emptyList(),
                material = Material.TRIPWIRE_HOOK,
                customModelData = emptyList(),
                customItemId = null,
                provider = KeyProvider.Vanilla,
                providerItemId = null,
                glowing = false,
            ),
            prizes = emptyList(),
        )
}
