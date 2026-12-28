package so.alaz.slate.gui.editor

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.nio.file.Path
import java.util.logging.Logger
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.NamedTextColor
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
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.message.fakePlaceholderApi
import so.alaz.taffy.platform.Text

class CrateEditorNameTileTest {
    @TempDir
    lateinit var dataFolder: Path

    private val logger = Logger.getAnonymousLogger()
    private val plain = PlainTextComponentSerializer.plainText()

    /** The item name last set on a tile of each material. */
    private val names = mutableMapOf<Material, Component>()

    /** The materials of the General and Keys tab tiles. */
    private val materials = listOf(
        Material.PAPER,
        Material.LIME_DYE,
        Material.TRIPWIRE_HOOK,
        Material.CLOCK,
        Material.ENDER_PEARL,
        Material.GRASS_BLOCK,
        Material.STONE_BUTTON,
        Material.NAME_TAG,
        Material.ENCHANTED_BOOK,
        Material.WRITABLE_BOOK,
    )

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
        materials.forEach { unmockkObject(it) }
    }

    @Test
    fun `the name tiles show the crate and key names formatted with their placeholders filled in`() {
        val messages = load(fakePlaceholderApi(logger, mapOf("%img_star%" to "*")))
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        materials.forEach(::recordNames)
        val crate = crate(name = "<gold>%img_star% Vote</gold>", keyName = "<aqua>Vote Key")
        val gui = CrateEditorGui(crate)

        render(gui, "renderGeneralTab", crate)
        val crateName = names.getValue(Material.PAPER)
        render(gui, "renderKeysTab", crate)
        val keyName = names.getValue(Material.NAME_TAG)

        assertEquals("Name: * Vote", plain.serialize(crateName))
        assertEquals(NamedTextColor.GOLD, colorOf(crateName, "Vote"))
        assertEquals("Name: Vote Key", plain.serialize(keyName))
        assertEquals(NamedTextColor.AQUA, colorOf(keyName, "Vote Key"))
    }

    @Test
    fun `the editor title shows the crate name formatted`() {
        val messages = load(fakePlaceholderApi(logger, emptyMap()))
        mockkObject(SlateAPI)
        every { SlateAPI.messages() } returns messages
        val gui = CrateEditorGui(crate(name = "<gold>Vote</gold>", keyName = "Vote Key"))

        val title = SlateGui::class.java.getDeclaredField("title").apply { isAccessible = true }.get(gui) as GuiTitle
        val rendered = title.render(null)

        assertEquals("Vote Editor", plain.serialize(rendered))
        assertEquals(NamedTextColor.GOLD, colorOf(rendered, "Vote"))
    }

    /** Makes an item of [material] constructible without a server, recording the name each tile sets. */
    private fun recordNames(material: Material) {
        val itemType = mockk<ItemType>()
        every { itemType.createItemStack(any()) } answers {
            val meta = mockk<ItemMeta>(relaxed = true)
            every { meta.displayName(any<Component>()) } answers { names[material] = firstArg() }
            mockk<ItemStack>(relaxed = true) { every { itemMeta } returns meta }
        }
        mockkObject(material)
        every { material.asItemType() } returns itemType
    }

    private fun render(gui: CrateEditorGui, tab: String, crate: CrateDefinition) {
        CrateEditorGui::class.java.getDeclaredMethod(tab, CrateDefinition::class.java)
            .apply { isAccessible = true }
            .invoke(gui, crate)
    }

    private fun load(text: Text): SlateMessages =
        SlateMessages.load(
            dataFolder,
            { javaClass.classLoader.getResourceAsStream("locales/en.yml") },
            logger,
            text,
            { PluginConfig() },
        ) { _, task -> task() }

    /** The color [content] is shown in: that of the text component holding it, or the nearest one around it. */
    private fun colorOf(component: Component, content: String, around: NamedTextColor? = null): NamedTextColor? {
        val color = component.color()?.let { NamedTextColor.namedColor(it.value()) } ?: around
        if (component is TextComponent && component.content().contains(content)) {
            return color
        }
        return component.children().firstNotNullOfOrNull { colorOf(it, content, color) }
    }

    private fun crate(name: String, keyName: String): CrateDefinition =
        CrateDefinition(
            id = "vote",
            name = name,
            keyDefinition = KeyDefinition(
                name = keyName,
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
