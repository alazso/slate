package so.alaz.slate.crate

import so.alaz.slate.item.CustomItemReference
import so.alaz.slate.item.InvalidItemReferenceException
import so.alaz.slate.item.ItemBuildRequest
import so.alaz.slate.item.ItemFactory
import so.alaz.slate.item.toItemBuildRequest
import so.alaz.taffy.hooks.CustomItemPlugin
import so.alaz.taffy.hooks.CustomItems

/**
 * A custom item of a crate that was not built when the crate was checked: the [setting] of the crate file that names
 * it, the [item] and the [reason].
 */
data class CrateItemProblem(
    val setting: String,
    val item: CustomItemReference,
    val reason: CustomItems.Built.Reason,
) {
    /** Whether the item plugin was still loading its items, so the item is checked again once it has loaded them. */
    val waiting: Boolean
        get() = reason == CustomItems.Built.Reason.NOT_READY

    /** The item and why it was not built, as one clause for a log line. */
    fun describe(): String = ItemFactory.describeMiss(item, reason)
}

/**
 * Checks that the custom items a crate names are built: its key item and each reward item. The item plugins run on
 * the calling thread, so call on a thread that may build items.
 */
object CrateItemChecks {
    /** The setting of the crate file that names the custom key item. */
    const val KEY_SETTING = "key.providerItemId"

    /** Whether [crate] names a custom item of [plugin]. */
    fun usesPlugin(crate: CrateDefinition, plugin: CustomItemPlugin): Boolean =
        namedItems(crate).any { it.item.plugin == plugin }

    /** Builds one of each custom item [crate] names and gives those that were not built, in the order of the file. */
    fun check(crate: CrateDefinition): List<CrateItemProblem> =
        namedItems(crate).mapNotNull { named ->
            miss(named.request)?.let { reason -> CrateItemProblem(named.setting, named.item, reason) }
        }

    /**
     * The custom items [crate] names, key first, then each reward item in the order of the file. A key whose id is
     * refused is left out, since the crate file's validation reports it.
     */
    private fun namedItems(crate: CrateDefinition): List<NamedItem> {
        val found = mutableListOf<NamedItem>()
        val key = try {
            crate.keyDefinition.customItem()
        } catch (_: InvalidItemReferenceException) {
            null
        }
        if (key != null) found += NamedItem(KEY_SETTING, key, ItemBuildRequest(customItem = key))
        crate.prizes.forEach { prize ->
            prize.items.forEachIndexed { index, item ->
                val customItem = item.customItem ?: return@forEachIndexed
                found += NamedItem(rewardSetting(prize, index), customItem, item.toItemBuildRequest().copy(amount = 1))
            }
        }
        return found
    }

    private fun miss(request: ItemBuildRequest): CustomItems.Built.Reason? {
        val outcome = ItemFactory.buildOutcome(request)
        return if (outcome.item == null) outcome.customItemMiss else null
    }

    private fun rewardSetting(prize: Prize, index: Int): String = "prizes.${prize.id}.items[$index].itemId"

    /** A custom [item] of a crate, the [setting] that names it and the [request] that builds one of it. */
    private data class NamedItem(val setting: String, val item: CustomItemReference, val request: ItemBuildRequest)
}
