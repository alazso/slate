package so.alaz.slate.item

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.slot
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.util.Base64
import java.util.function.Consumer
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.UnsafeValues
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.hooks.HookState
import so.alaz.taffy.hooks.HookStatus

class ItemFactoryTest {
    private val items = mockk<CustomItems>()

    @AfterEach
    fun releaseCustomItems() {
        SlateCustomItems.hold(null)
        ItemFactory.failedAtLastCheck(emptySet())
        unmockkObject(MissingItemPlaceholder)
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `a custom item that is not built shows as the placeholder of its reference and reason`() {
        val placeholder = mockk<ItemStack>()
        mockkObject(MissingItemPlaceholder)
        every { MissingItemPlaceholder.create(any(), any()) } returns placeholder
        SlateCustomItems.hold(items)
        val ruby = CustomItemReference.parse("nexo:ruby")

        for (reason in listOf(
            CustomItems.Built.Reason.NOT_READY,
            CustomItems.Built.Reason.UNKNOWN_ID,
            CustomItems.Built.Reason.FAILED,
            CustomItems.Built.Reason.PLUGIN_OFF,
        )) {
            every { items.build("nexo:ruby") } returns CustomItems.Built(null, reason)

            val shown = ItemFactory.buildVisual(ItemBuildRequest(material = "STONE", customItem = ruby), Material.PAPER)

            assertSame(placeholder, shown)
            verify { MissingItemPlaceholder.create(ruby, reason) }
        }
    }

    @Test
    fun `the placeholder is a barrier, neither stone nor paper`() {
        val material = MissingItemPlaceholder.MATERIAL

        assertEquals(Material.BARRIER, material)
        assertFalse(material == Material.STONE || material == Material.PAPER)
    }

    @Test
    fun `a plugin that throws from a build misses with FAILED and is reported under its hook`() {
        val reported = java.util.concurrent.CopyOnWriteArrayList<String>()
        so.alaz.slate.util.LogUtil.init(
            java.util.logging.Logger.getAnonymousLogger().apply { useParentHandlers = false },
            so.alaz.taffy.platform.ErrorReports().apply { install { source, _ -> reported += source } },
        )
        try {
            every { items.build("nexo:ruby") } throws IllegalStateException("Nexo broke")
            SlateCustomItems.hold(items)

            val built = SlateCustomItems.build(CustomItemReference.parse("nexo:ruby"))

            assertNull(built.item())
            assertEquals(CustomItems.Built.Reason.FAILED, built.reason())
            assertEquals(listOf("hook.nexo"), reported.toList())
        } finally {
            so.alaz.slate.util.LogUtil.init(
                java.util.logging.Logger.getLogger("Slate"),
                so.alaz.taffy.platform.ErrorReports().apply { clear() },
            )
        }
    }

    @Test
    fun `loading reads whether the plugin's status is LOADING`() {
        every { items.statuses() } returns listOf(
            HookStatus("Nexo", HookState.LOADING, "1.0", null),
            HookStatus("ItemsAdder", HookState.ON, "4.0", null),
        )
        SlateCustomItems.hold(items)

        assertTrue(SlateCustomItems.loading(CustomItemPlugin.NEXO))
        assertFalse(SlateCustomItems.loading(CustomItemPlugin.ITEMSADDER))
        assertFalse(SlateCustomItems.loading(CustomItemPlugin.CRAFTENGINE))
        SlateCustomItems.hold(null)
        assertFalse(SlateCustomItems.loading(CustomItemPlugin.NEXO))
    }

    @Test
    fun `a serialized stack that does not decode falls back to the custom item of the same request and says why`() {
        val stack = mockk<ItemStack>(relaxed = true)
        every { items.build("nexo:ruby") } returns CustomItems.Built(stack, null)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(
                serialized = "serialized:not base64",
                customItem = CustomItemReference.parse("nexo:ruby"),
                amount = 2,
            ),
        )

        assertSame(stack, outcome.item)
        verify { stack.amount = 2 }
        val undecodable = checkNotNull(outcome.undecodable)
        assertTrue(undecodable.startsWith("Item reference holds invalid base64 after 'serialized:'"), undecodable)
    }

    @Test
    fun `a serialized stack that does not decode and has nothing to fall back to builds nothing and says why`() {
        val unsafe = serverUnsafe()
        every { unsafe.deserializeItem(any()) } throws IllegalArgumentException("Unexpected end of ZLIB input stream")

        val outcome = ItemFactory.buildOutcome(ItemBuildRequest(serialized = "serialized:AQID"))

        assertNull(outcome.item)
        assertNull(outcome.customItemMiss)
        assertEquals(
            "The server refused the bytes of the item reference, which are corrupt or were written by a newer data " +
                "version: Unexpected end of ZLIB input stream",
            outcome.undecodable,
        )
    }

    @Test
    fun `a serialized stack decodes from a serialized reference and from bare base64, before the custom item`() {
        val bytes = byteArrayOf(31, -117, 8, 0)
        val encoded = Base64.getEncoder().encodeToString(bytes)
        val unsafe = serverUnsafe()
        SlateCustomItems.hold(items)

        for (stored in listOf("serialized:$encoded", encoded)) {
            val decoded = mockk<ItemStack>()
            every { decoded.amount } returns 4
            every { decoded.amount = 4 } just Runs
            every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } returns decoded

            val outcome = ItemFactory.buildOutcome(
                ItemBuildRequest(serialized = stored, customItem = CustomItemReference.parse("nexo:ruby"), amount = 2),
            )

            assertSame(decoded, outcome.item, stored)
            assertNull(outcome.undecodable, stored)
        }
        verify(exactly = 0) { items.build(any()) }
    }

    @Test
    fun `an overlay that cannot be applied to a serialized stack that decoded is reported as the overlay, not as a decode`() {
        val bytes = byteArrayOf(31, -117, 8, 0)
        val unsafe = serverUnsafe()
        SlateCustomItems.hold(items)
        val decoded = mockk<ItemStack>()
        val copy = mockk<ItemStack>()
        every { decoded.amount } returns 1
        every { decoded.amount = 1 } just Runs
        every { decoded.clone() } returns copy
        every { copy.editMeta(any<Consumer<ItemMeta>>()) } throws IllegalArgumentException("the meta refused the name")
        every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } returns decoded

        val failure = assertThrows<IllegalArgumentException> {
            ItemFactory.buildOutcome(
                ItemBuildRequest(
                    serialized = "serialized:" + Base64.getEncoder().encodeToString(bytes),
                    customItem = CustomItemReference.parse("nexo:ruby"),
                    overlay = ItemOverlay(name = "<gold>Ruby</gold>"),
                ),
            )
        }

        assertEquals(
            "the name, lore, glint, model or pdc of the item could not be applied: the meta refused the name",
            failure.message,
        )
        verify(exactly = 0) { items.build(any()) }
    }

    @Test
    fun `the overlay is applied to a copy through ItemBuilder, with name and lore not italic and pdc values as strings`() {
        val built = mockk<ItemStack>()
        val copy = mockk<ItemStack>()
        val meta = mockk<ItemMeta>(relaxed = true)
        val pdc = mockk<PersistentDataContainer>(relaxed = true)
        every { built.amount } returns 1
        every { built.amount = 1 } just Runs
        every { built.clone() } returns copy
        every { copy.editMeta(any<Consumer<ItemMeta>>()) } answers {
            firstArg<Consumer<ItemMeta>>().accept(meta)
            true
        }
        every { meta.persistentDataContainer } returns pdc
        val name = slot<Component>()
        val lore = slot<List<Component>>()
        every { meta.displayName(capture(name)) } just Runs
        every { meta.lore(capture(lore)) } just Runs
        every { items.build("nexo:ruby") } returns CustomItems.Built(built, null)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(
                customItem = CustomItemReference.parse("nexo:ruby"),
                overlay = ItemOverlay(
                    name = "<gold>Ruby</gold>",
                    lore = listOf("<gray>Shiny</gray>"),
                    glint = true,
                    pdc = mapOf("slate:reward_id" to "rare", "not a key" to "skipped"),
                ),
            ),
        )

        assertSame(copy, outcome.item)
        assertEquals(TextDecoration.State.FALSE, name.captured.decoration(TextDecoration.ITALIC))
        assertEquals(listOf(TextDecoration.State.FALSE), lore.captured.map { it.decoration(TextDecoration.ITALIC) })
        verify { meta.setEnchantmentGlintOverride(true) }
        verify(exactly = 1) { pdc.set(any<NamespacedKey>(), any<PersistentDataType<String, String>>(), any<String>()) }
        verify { pdc.set(NamespacedKey("slate", "reward_id"), PersistentDataType.STRING, "rare") }
        verify(exactly = 0) { built.editMeta(any<Consumer<ItemMeta>>()) }
    }

    @Test
    fun `a name or lore line that is italic as a whole stays italic, and text without italic is not italic`() {
        val built = mockk<ItemStack>()
        val copy = mockk<ItemStack>()
        val meta = mockk<ItemMeta>(relaxed = true)
        every { built.amount } returns 1
        every { built.amount = 1 } just Runs
        every { built.clone() } returns copy
        every { copy.editMeta(any<Consumer<ItemMeta>>()) } answers {
            firstArg<Consumer<ItemMeta>>().accept(meta)
            true
        }
        val name = slot<Component>()
        val lore = slot<List<Component>>()
        every { meta.displayName(capture(name)) } just Runs
        every { meta.lore(capture(lore)) } just Runs
        every { items.build("nexo:ruby") } returns CustomItems.Built(built, null)
        SlateCustomItems.hold(items)

        ItemFactory.buildOutcome(
            ItemBuildRequest(
                customItem = CustomItemReference.parse("nexo:ruby"),
                overlay = ItemOverlay(
                    name = "<italic>Ruby</italic>",
                    lore = listOf("<i>Shiny", "<gold><italic>Rare</italic></gold>", "<gray>Plain</gray>", "Cut <i>gem"),
                ),
            ),
        )

        assertEquals(true, effectiveItalic(name.captured, "Ruby"))
        assertEquals(
            listOf(true, true, false, false, true),
            listOf(
                effectiveItalic(lore.captured[0], "Shiny"),
                effectiveItalic(lore.captured[1], "Rare"),
                effectiveItalic(lore.captured[2], "Plain"),
                effectiveItalic(lore.captured[3], "Cut "),
                effectiveItalic(lore.captured[3], "gem"),
            ),
        )
    }

    /**
     * Whether the text component of [component] whose content is [content] shows italic, starting from the italic the
     * client shows a custom name or lore line in and applying the italic of each parent to the children that do not
     * set their own, or null when no text component holds [content].
     */
    private fun effectiveItalic(component: Component, content: String, inherited: Boolean = true): Boolean? {
        val italic = when (component.decoration(TextDecoration.ITALIC)) {
            TextDecoration.State.TRUE -> true
            TextDecoration.State.FALSE -> false
            else -> inherited
        }
        if (component is TextComponent && component.content() == content) return italic
        return component.children().firstNotNullOfOrNull { effectiveItalic(it, content, italic) }
    }

    @Test
    fun `an overlay that sets nothing leaves the built item as it is, and glint false takes no glint off`() {
        val built = mockk<ItemStack>()
        every { built.amount } returns 1
        every { built.amount = 1 } just Runs
        every { items.build("nexo:ruby") } returns CustomItems.Built(built, null)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(
                customItem = CustomItemReference.parse("nexo:ruby"),
                overlay = ItemOverlay(lore = emptyList(), glint = false, itemModel = " ", customModelData = emptyList()),
            ),
        )

        assertSame(built, outcome.item)
    }

    /** The [UnsafeValues] that `Bukkit.getUnsafe()` gives for the rest of the test. */
    private fun serverUnsafe(): UnsafeValues {
        val unsafe = mockk<UnsafeValues>()
        mockkStatic(Bukkit::class)
        every { Bukkit.getUnsafe() } returns unsafe
        return unsafe
    }

    @Test
    fun `a custom item is built through the CustomItems held with its reference and the request amount`() {
        val stack = mockk<ItemStack>(relaxed = true)
        every { items.build("craftengine:default:topaz") } returns CustomItems.Built(stack, null)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(
                material = "DIAMOND",
                customItem = CustomItemReference.parse("craftengine:default:topaz"),
                amount = 3,
            ),
        )

        assertSame(stack, outcome.item)
        assertNull(outcome.customItemMiss)
        verify { stack.amount = 3 }
    }

    @Test
    fun `a custom item that is not built gives the reason and no material fallback`() {
        every { items.build("mmoitems:SWORD:CUTLASS") } returns CustomItems.Built(null, CustomItems.Built.Reason.UNKNOWN_ID)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(material = "DIAMOND", customItem = CustomItemReference.parse("mmoitems:SWORD:CUTLASS")),
        )

        assertNull(outcome.item)
        assertEquals(CustomItems.Built.Reason.UNKNOWN_ID, outcome.customItemMiss)
    }

    @Test
    fun `with no CustomItems held a custom item misses with PLUGIN_OFF`() {
        val outcome = ItemFactory.buildOutcome(ItemBuildRequest(customItem = CustomItemReference.parse("nexo:ruby")))

        assertNull(outcome.item)
        assertEquals(CustomItems.Built.Reason.PLUGIN_OFF, outcome.customItemMiss)
    }

    @Test
    fun `a request without material, custom item or serialized stack builds nothing`() {
        val outcome = ItemFactory.buildOutcome(ItemBuildRequest(material = " "))

        assertNull(outcome.item)
        assertNull(outcome.customItemMiss)
    }

    @Test
    fun `close closes the CustomItems held once, and builds then miss with PLUGIN_OFF`() {
        every { items.close() } just Runs
        SlateCustomItems.hold(items)

        SlateCustomItems.close()
        SlateCustomItems.close()

        verify(exactly = 1) { items.close() }
        assertEquals(
            CustomItems.Built.Reason.PLUGIN_OFF,
            SlateCustomItems.build(CustomItemReference.parse("nexo:ruby")).reason(),
        )
    }

    @Test
    fun `describeMiss names the reference, the plugin and the reason`() {
        val message = ItemFactory.describeMiss(
            CustomItemReference.parse("nexo:ruby"),
            CustomItems.Built.Reason.NOT_READY,
        )

        assertTrue(message.startsWith("nexo:ruby was not built"), message)
        assertTrue(message.contains("Nexo is still loading its items"), message)
        assertTrue(message.endsWith("(NOT_READY)"), message)
    }
}
