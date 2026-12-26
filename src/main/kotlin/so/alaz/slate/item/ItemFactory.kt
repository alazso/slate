package so.alaz.slate.item

import net.kyori.adventure.text.Component
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import so.alaz.slate.message.SlateText
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.hooks.CustomItems
import so.alaz.taffy.platform.ItemBuilder
import so.alaz.taffy.platform.PdcKey

/**
 * The item of a reward, key or menu tile: a serialized stack when [serialized] is set and decodes, otherwise the
 * custom item [customItem] names when it is set, otherwise [material] with an optional `x 3`, `* 3` or `:3` amount
 * suffix. [serialized] is read by [ItemBuilder.deserializeAnyOrThrow], so it is a `serialized:<base64>` reference or
 * the bare base64 Slate 0.6.0 wrote.
 */
data class ItemBuildRequest(
    val material: String? = null,
    val customItem: CustomItemReference? = null,
    val serialized: String? = null,
    val amount: Int = 1,
    val overlay: ItemOverlay = ItemOverlay(),
)

/**
 * What [ItemFactory] sets on a built item through [ItemBuilder]: the name and lore, rendered as owner text without
 * the default italic, the glint when [glint] is true, the item model when [itemModel] is a namespaced key, the floats
 * of the custom model data, and each [pdc] value as a string under the namespaced key it is mapped from. A null [name]
 * or [lore], an empty [lore] or [customModelData], a [glint] that is not true and an [itemModel] that is not a
 * namespaced key set nothing, and a [pdc] entry whose key is not a namespaced key is skipped.
 */
data class ItemOverlay(
    val name: String? = null,
    val lore: List<String>? = null,
    val glint: Boolean? = null,
    val customModelData: List<Float> = emptyList(),
    val itemModel: String? = null,
    val pdc: Map<String, String> = emptyMap(),
) {
    /** Whether the overlay sets nothing, so a built item is left as it was built. */
    fun isEmpty(): Boolean =
        name == null && lore.isNullOrEmpty() && glint != true && customModelData.isEmpty() &&
            itemModelKey() == null && pdc.isEmpty()

    /** [itemModel] as a namespaced key, or null when it is blank or not one. */
    fun itemModelKey(): NamespacedKey? = itemModel?.trim()?.takeIf { it.isNotEmpty() }?.let(NamespacedKey::fromString)
}

/**
 * What [ItemFactory.buildOutcome] made of a request: the item, or none with [customItemMiss] set when the custom item
 * plugin built none. [undecodable] is why the serialized stack of the request did not decode, when it did not, also
 * when the custom item or material of the request was built in its place.
 */
data class ItemBuildOutcome(
    val item: ItemStack?,
    val customItemMiss: CustomItems.Built.Reason? = null,
    val undecodable: String? = null,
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

    /**
     * Builds the item of [request] as [build] does, and says why a custom item was not built or the serialized stack
     * did not decode. A decoded stack keeps its own amount, and the overlay of [request] is applied to the built item
     * through [ItemBuilder], or the item is left as built when the overlay [ItemOverlay.isEmpty].
     *
     * @throws IllegalArgumentException naming the overlay, when the server refuses the overlay of [request] on the
     *     built item
     */
    fun buildOutcome(request: ItemBuildRequest): ItemBuildOutcome {
        var undecodable: String? = null
        val serialized = request.serialized?.takeIf { it.isNotBlank() }
        if (serialized != null) {
            val decoded = try {
                ItemBuilder.deserializeAnyOrThrow(serialized)
            } catch (failure: IllegalArgumentException) {
                undecodable = failure.message ?: failure.javaClass.simpleName
                null
            }
            if (decoded != null) return finish(decoded, request)
        }
        val customItem = request.customItem
        if (customItem != null) {
            val built = SlateCustomItems.build(customItem)
            val item = built.item() ?: return ItemBuildOutcome(null, built.reason(), undecodable)
            item.amount = request.amount.coerceAtLeast(1)
            return finish(item, request, undecodable)
        }
        return vanilla(request)?.let { finish(it, request, undecodable) } ?: ItemBuildOutcome(null, null, undecodable)
    }

    private fun finish(stack: ItemStack, request: ItemBuildRequest, undecodable: String? = null): ItemBuildOutcome {
        stack.amount = stack.amount.coerceAtLeast(1)
        val item = try {
            applyOverlay(stack, request.overlay)
        } catch (failure: IllegalArgumentException) {
            throw IllegalArgumentException(
                "the name, lore, glint, model or pdc of the item could not be applied: " +
                    (failure.message ?: failure.javaClass.simpleName),
                failure,
            )
        }
        return ItemBuildOutcome(item, undecodable = undecodable)
    }

    /** [stack] with [overlay] applied through [ItemBuilder], as a copy, or [stack] itself when [overlay] is empty. */
    private fun applyOverlay(stack: ItemStack, overlay: ItemOverlay): ItemStack {
        if (overlay.isEmpty()) return stack
        val builder = ItemBuilder(stack)
        overlay.name?.let { builder.name(ownerLine(it)) }
        overlay.lore?.let { lines -> builder.lore(lines.map(::ownerLine)) }
        if (overlay.glint == true) builder.glow(true)
        overlay.itemModelKey()?.let(builder::itemModel)
        if (overlay.customModelData.isNotEmpty()) builder.customModelData(overlay.customModelData, LogUtil.logger())
        overlay.pdc.forEach { (key, value) ->
            val namespaced = NamespacedKey.fromString(key) ?: return@forEach
            builder.tag(PdcKey(namespaced, PersistentDataType.STRING), value)
        }
        return builder.build()
    }

    /**
     * [text] rendered as owner text under an empty parent. [ItemBuilder] sets italic false on the component it is
     * given, so the parent takes it and an italic that [text] sets on its whole line still applies.
     */
    private fun ownerLine(text: String): Component = Component.text().append(SlateText.owner(text)).build()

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
