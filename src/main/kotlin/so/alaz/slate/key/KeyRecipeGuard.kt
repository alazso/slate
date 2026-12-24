package so.alaz.slate.key

import java.util.function.Predicate
import org.bukkit.NamespacedKey
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import so.alaz.slate.SlateKeys
import so.alaz.taffy.platform.ErrorReports
import so.alaz.taffy.platform.PdcKey
import so.alaz.taffy.platform.RecipeGuard

/**
 * Keeps Slate's physical keys out of the recipes of the `minecraft` namespace through Taffy's [RecipeGuard], in the
 * crafting grid, the crafter and the smithing table. Recipes of other namespaces are left to the plugins that own them.
 */
internal object KeyRecipeGuard {
    /** The stations guarded beyond the crafting grid and the crafter, which [RecipeGuard] always guards. */
    val STATIONS: Set<RecipeGuard.Station> = setOf(RecipeGuard.Station.SMITHING)

    /**
     * Accepts a stack that carries [crateIdTag] in its persistent data, whatever the tag's value. Reads only the
     * stack's persistent data view and changes nothing, so it may run on any region thread at once.
     */
    fun carriesCrateId(crateIdTag: PdcKey<String, String>): Predicate<ItemStack> {
        val key = crateIdTag.key()
        return Predicate { stack -> stack.persistentDataContainer.has(key) }
    }

    /**
     * Registers the guard for the stacks that carry [crateIdTag]. Call while [plugin] is enabled, on the thread that
     * enables it. The server unregisters the guard when [plugin] disables.
     */
    fun protect(
        plugin: Plugin,
        errors: ErrorReports,
        crateIdTag: NamespacedKey = SlateKeys.KEY_CRATE_ID,
    ): RecipeGuard =
        RecipeGuard.protect(
            plugin,
            errors,
            carriesCrateId(PdcKey(crateIdTag, PersistentDataType.STRING)),
            STATIONS,
        )
}
