package so.alaz.slate.opening

import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.bukkit.Material
import org.bukkit.inventory.ItemStack

/**
 * Makes [SnapshotStacks.encode] and [SnapshotStacks.decode] work without a server: one unit of a stack encodes as
 * [encoded] of its material, and decodes as an [InventorySlots.stack] of one of that material.
 */
object FakeItemCodec {
    private const val PREFIX = "unit:"

    fun install() {
        mockkObject(SnapshotStacks)
        every { SnapshotStacks.encode(any()) } answers { encoded(firstArg<ItemStack>().type) }
        every { SnapshotStacks.decode(any()) } answers {
            val text = firstArg<String>()
            require(text.startsWith(PREFIX)) { "'$text' is not an encoded stack" }
            InventorySlots.stack(Material.valueOf(text.removePrefix(PREFIX)), 1)
        }
    }

    fun uninstall() = unmockkObject(SnapshotStacks)

    /** The text one unit of [material] encodes as. */
    fun encoded(material: Material): String = "$PREFIX${material.name}"
}
