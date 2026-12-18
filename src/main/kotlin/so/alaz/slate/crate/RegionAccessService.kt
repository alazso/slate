package so.alaz.slate.crate

import org.bukkit.Location
import org.bukkit.plugin.Plugin
import so.alaz.taffy.hooks.Detected
import so.alaz.taffy.hooks.HookStatus
import so.alaz.taffy.hooks.RegionProvider
import so.alaz.taffy.platform.ErrorReports

/** Region lookups for the region allow and deny lists of a crate. */
interface RegionAccessService {
    /** Whether lookups reach the region plugin now. */
    val available: Boolean

    /**
     * The ids of every region covering the block at [location], as the region plugin stores them, and empty while
     * [available] is false or the lookup fails. A failed lookup is logged and reported by the region provider. Ids are
     * compared with [String.equals] ignoring case, never after lowering them in a fixed locale. May be called from
     * any thread.
     */
    fun regionsAt(location: Location): List<String>
}

object NoopRegionAccessService : RegionAccessService {
    override val available: Boolean = false

    override fun regionsAt(location: Location): List<String> = emptyList()
}

/**
 * Region lookups through Taffy's [RegionProvider.worldGuard]. It holds no detection result before [detect] and is then
 * not available.
 */
class WorldGuardRegionAccessService : RegionAccessService {
    @Volatile
    private var detected: Detected<RegionProvider>? = null

    /**
     * Detects WorldGuard for [owner] and holds the result in place of the one held. Call on the server thread while
     * [owner] is enabled.
     */
    fun detect(owner: Plugin, errors: ErrorReports) {
        detected = RegionProvider.worldGuard(owner, errors, true)
    }

    /** Holds [result] in place of the detection result held. */
    internal fun hold(result: Detected<RegionProvider>?) {
        detected = result
    }

    /** The state of WorldGuard now, or null before [detect]. May be called from any thread. */
    fun status(): HookStatus? = detected?.status()

    override val available: Boolean
        get() = detected?.provider()?.available() == true

    override fun regionsAt(location: Location): List<String> =
        detected?.provider()?.regionsAt(location).orEmpty()
}
