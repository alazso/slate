package so.alaz.slate.opening

import java.util.Base64
import org.bukkit.inventory.ItemStack
import so.alaz.taffy.platform.ItemBuilder

/**
 * The text a pending prize stores for one unit of an item, [so.alaz.slate.storage.SnapshotItem.Stack.stack]: the
 * base64 of the bytes [ItemStack.serializeAsBytes] writes, which keep every data component and the custom data of item
 * plugins. It is stored without the `serialized:` prefix of crate files, the form Slate 0.8.0 reads, since servers of
 * both versions may share one database.
 */
internal object SnapshotStacks {
    /** The stored text of one unit of [stack]. Throws when [stack] cannot be serialized, such as an empty stack. */
    fun encode(stack: ItemStack): String = Base64.getEncoder().encodeToString(stack.asOne().serializeAsBytes())

    /**
     * The stack [text] holds, read by [ItemBuilder.deserializeAnyOrThrow], which reads [encode]'s form and a
     * `serialized:<base64>` reference.
     *
     * @throws IllegalArgumentException naming why [text] does not decode
     */
    fun decode(text: String): ItemStack = ItemBuilder.deserializeAnyOrThrow(text)
}
