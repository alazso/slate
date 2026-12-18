package so.alaz.slate.item

import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
        unmockkObject(ItemStackCodec, MissingItemPlaceholder)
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
    fun `a serialized stack that does not decode falls back to the custom item of the same request`() {
        mockkObject(ItemStackCodec)
        every { ItemStackCodec.deserialize("stale") } returns null
        val stack = mockk<ItemStack>(relaxed = true)
        every { items.build("nexo:ruby") } returns CustomItems.Built(stack, null)
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(serialized = "stale", customItem = CustomItemReference.parse("nexo:ruby"), amount = 2),
        )

        assertSame(stack, outcome.item)
        verify { stack.amount = 2 }
    }

    @Test
    fun `a serialized stack that decodes is used before the custom item`() {
        val decoded = mockk<ItemStack>(relaxed = true)
        mockkObject(ItemStackCodec)
        every { ItemStackCodec.deserialize("good") } returns decoded
        SlateCustomItems.hold(items)

        val outcome = ItemFactory.buildOutcome(
            ItemBuildRequest(serialized = "good", customItem = CustomItemReference.parse("nexo:ruby")),
        )

        assertSame(decoded, outcome.item)
        verify(exactly = 0) { items.build(any()) }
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
