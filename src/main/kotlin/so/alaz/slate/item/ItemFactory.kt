package so.alaz.slate.item

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import so.alaz.taffy.hooks.CustomItems

/**
 * The item of a reward, key or menu tile: a serialized stack when [serialized] is set and decodes, otherwise the
 * custom item [customItem] names when it is set, otherwise [material] with an optional `x 3`, `* 3` or `:3` amount
 * suffix.
 */
data class ItemBuildRequest(
    val material: String? = null,
    val customItem: CustomItemReference? = null,
    val serialized: String? = null,
    val amount: Int = 1,
    val overlay: ItemOverlay = ItemOverlay(),
)

data class ItemOverlay(
    val name: String? = null,
    val lore: List<String>? = null,
    val glint: Boolean? = null,
    val customModelData: List<Float> = emptyList(),
    val itemModel: String? = null,
    val pdc: Map<String, String> = emptyMap(),
)

/**
 * What [ItemFactory.buildOutcome] made of a request: the item, or none with [customItemMiss] set when the custom item
 * plugin built none.
 */
data class ItemBuildOutcome(
    val item: ItemStack?,
    val customItemMiss: CustomItems.Built.Reason? = null,
)

/**
 * Canonical item construction entrypoint. Custom items are built through [SlateCustomItems] on the calling thread, so
 * a build of a custom item is called on the thread that owns the item.
 *
 * Runtime contract:
 * - Gameplay delivery paths should call [build].
 * - GUI/display visual-only paths should call [buildVisual], which shows a custom item that is not built as a
 *   [MissingItemPlaceholder].
 */
object ItemFactory {
    @Volatile
    private var failedItems: Set<CustomItemReference> = emptySet()

    fun build(request: ItemBuildRequest): ItemStack? = buildOutcome(request).item

    /** Builds the item of [request] as [build] does, and says why a custom item was not built. */
    fun buildOutcome(request: ItemBuildRequest): ItemBuildOutcome {
        val decoded = request.serialized?.takeIf { it.isNotBlank() }?.let(ItemStackCodec::deserialize)
        if (decoded != null) return finish(decoded, request)
        val customItem = request.customItem
        if (customItem != null) {
            val built = SlateCustomItems.build(customItem)
            val item = built.item() ?: return ItemBuildOutcome(null, built.reason())
            item.amount = request.amount.coerceAtLeast(1)
            return finish(item, request)
        }
        return vanilla(request)?.let { finish(it, request) } ?: ItemBuildOutcome(null)
    }

    private fun finish(stack: ItemStack, request: ItemBuildRequest): ItemBuildOutcome {
        stack.amount = stack.amount.coerceAtLeast(1)
        ItemOverlaySupport.applyItemOverlay(stack, request.overlay)
        return ItemBuildOutcome(stack)
    }

    /**
     * Sets the custom items whose plugin failed to build them when the crates were last checked, replacing the set
     * before. Until the next call, [buildVisual] shows each of them as the [MissingItemPlaceholder] of
     * [CustomItems.Built.Reason.FAILED] without calling the item plugin. [build] and [buildOutcome] still call it.
     * Thread-safe.
     */
    fun failedAtLastCheck(items: Set<CustomItemReference>) {
        failedItems = items.toSet()
    }

    /**
     * Builds one item of [request] for a menu or display. A custom item that is not built, or that is in the set
     * [failedAtLastCheck] was last given and has no [ItemBuildRequest.serialized] stack, shows as the
     * [MissingItemPlaceholder] of its reference and reason. Any other request that builds nothing shows as
     * [fallbackMaterial].
     */
    fun buildVisual(
        request: ItemBuildRequest,
        fallbackMaterial: Material = Material.CHEST,
    ): ItemStack {
        val failed = request.customItem
        if (failed != null && request.serialized.isNullOrBlank() && failed in failedItems) {
            return MissingItemPlaceholder.create(failed, CustomItems.Built.Reason.FAILED)
        }
        val outcome = buildOutcome(request.copy(amount = 1))
        outcome.item?.let { return it }
        val customItem = request.customItem
        val miss = outcome.customItemMiss
        if (customItem != null && miss != null) return MissingItemPlaceholder.create(customItem, miss)
        return ItemStack(fallbackMaterial)
    }

    fun canResolve(request: ItemBuildRequest): Boolean =
        build(request.copy(amount = 1)) != null

    /** Why the custom item [reference] names was not built, as one clause for a log line or a validation error. */
    fun describeMiss(reference: CustomItemReference, reason: CustomItems.Built.Reason?): String =
        "${reference.text} was not built: ${describeReason(reference, reason)}"

    /** Why the custom item [reference] names was not built, ending with the name of [reason] in brackets. */
    fun describeReason(reference: CustomItemReference, reason: CustomItems.Built.Reason?): String {
        val plugin = reference.plugin.plugin()
        val why = when (reason) {
            CustomItems.Built.Reason.PLUGIN_OFF -> "$plugin is not installed, not enabled or not visible to Slate"
            CustomItems.Built.Reason.NOT_READY -> "$plugin is still loading its items"
            CustomItems.Built.Reason.UNKNOWN_ID -> "$plugin has no item with that id"
            CustomItems.Built.Reason.UNKNOWN_PLUGIN -> "no item plugin knows it"
            CustomItems.Built.Reason.FAILED -> "$plugin failed to build it"
            else -> "$plugin built no item"
        }
        return "$why (${reason?.name ?: "NO_ITEM"})"
    }

    private fun vanilla(request: ItemBuildRequest): ItemStack? {
        val raw = request.material?.trim().orEmpty()
        if (raw.isBlank()) return null
        val amountFromSuffix = parseAmountFromSuffix(raw)
        val materialToken = amountFromSuffix?.first ?: raw
        val amount = amountFromSuffix?.second ?: request.amount.coerceAtLeast(1)
        if (amount <= 0) return null
        val material = Material.matchMaterial(materialToken) ?: return null
        return ItemStack(material, amount)
    }

    private fun parseAmountFromSuffix(raw: String): Pair<String, Int>? {
        val starOrX = Regex("""^\s*(.+?)\s*[*xX]\s*(\d+)\s*$""").matchEntire(raw)
        if (starOrX != null) {
            return starOrX.groupValues[1].trim() to starOrX.groupValues[2].toInt()
        }

        val colon = Regex("""^\s*(.+):(\d+)\s*$""").matchEntire(raw)
        if (colon != null) {
            return colon.groupValues[1].trim() to colon.groupValues[2].toInt()
        }

        return null
    }
}
