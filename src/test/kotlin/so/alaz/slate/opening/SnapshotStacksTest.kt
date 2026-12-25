package so.alaz.slate.opening

import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.util.Base64
import org.bukkit.Bukkit
import org.bukkit.UnsafeValues
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class SnapshotStacksTest {
    private val bytes = byteArrayOf(31, -117, 8, 0, 7)

    @AfterEach
    fun tearDown() {
        unmockkStatic(Bukkit::class)
    }

    @Test
    fun `one unit of a stack is stored as the bare base64 of its bytes, without the serialized prefix`() {
        val stack = mockk<ItemStack>()
        val unit = mockk<ItemStack>()
        every { stack.asOne() } returns unit
        every { unit.serializeAsBytes() } returns bytes

        assertEquals(Base64.getEncoder().encodeToString(bytes), SnapshotStacks.encode(stack))
    }

    @Test
    fun `a stored stack decodes from the bare base64 and from a serialized reference`() {
        val unsafe = mockk<UnsafeValues>()
        mockkStatic(Bukkit::class)
        every { Bukkit.getUnsafe() } returns unsafe
        val decoded = mockk<ItemStack>()
        every { unsafe.deserializeItem(match { it.contentEquals(bytes) }) } returns decoded
        val text = Base64.getEncoder().encodeToString(bytes)

        assertSame(decoded, SnapshotStacks.decode(text))
        assertSame(decoded, SnapshotStacks.decode("serialized:$text"))
        assertThrows<IllegalArgumentException> { SnapshotStacks.decode("not base64") }
    }
}
