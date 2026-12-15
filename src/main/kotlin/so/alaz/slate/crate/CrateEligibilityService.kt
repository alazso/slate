package so.alaz.slate.crate

import java.time.Instant
import org.bukkit.Location
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.opening.FailureReason
import so.alaz.slate.util.WorldRestrictionUtil

enum class CrateVisibility {
    VISIBLE,
    HIDDEN,
}

data class CrateOpenEligibility(
    val allowed: Boolean,
    val failureReason: FailureReason? = null,
)

class CrateEligibilityService(
    private val regionAccessService: RegionAccessService = NoopRegionAccessService,
    private val clock: () -> Instant = { Instant.now() },
) {
    /** Whether [crate] is listed for [sender]. Reads the permissions of [sender], so call on the thread that owns it. */
    fun visibilityFor(sender: CommandSender?, crate: CrateDefinition): CrateVisibility {
        if (crate.lifecycle.state == CrateState.ARCHIVED) return CrateVisibility.HIDDEN
        if (crate.lifecycle.state == CrateState.HIDDEN) return CrateVisibility.HIDDEN
        if (crate.lifecycle.state == CrateState.SEASONAL && !crate.lifecycle.isOpenInSeason(clock())) {
            return CrateVisibility.HIDDEN
        }
        if (sender != null && !hasRequiredPermissions(sender, crate.requirements.permissions.list)) {
            return CrateVisibility.HIDDEN
        }
        return CrateVisibility.VISIBLE
    }

    /** Whether [sender] may preview [crate]. Reads the permissions of [sender], so call on the thread that owns it. */
    fun canPreview(sender: CommandSender, crate: CrateDefinition): CrateOpenEligibility {
        if (crate.lifecycle.state == CrateState.ARCHIVED) return CrateOpenEligibility(false, FailureReason.CRATE_ARCHIVED)
        if (crate.lifecycle.state == CrateState.SEASONAL && !crate.lifecycle.isOpenInSeason(clock())) {
            return CrateOpenEligibility(false, FailureReason.CRATE_OUT_OF_SEASON)
        }
        if (!hasRequiredPermissions(sender, crate.requirements.permissions.preview)) {
            return CrateOpenEligibility(false, FailureReason.MISSING_PERMISSION)
        }
        return CrateOpenEligibility(true)
    }

    /**
     * Whether [player] may open [crate]: its state, the permissions of [player], its allowed worlds and its region
     * lists. Reads the permissions, world and location of [player], so call on the thread that owns [player].
     */
    fun canOpen(player: Player, crate: CrateDefinition): CrateOpenEligibility {
        if (crate.lifecycle.state == CrateState.ARCHIVED) return CrateOpenEligibility(false, FailureReason.CRATE_ARCHIVED)
        if (crate.lifecycle.state == CrateState.DISABLED) return CrateOpenEligibility(false, FailureReason.CRATE_DISABLED)
        if (crate.lifecycle.state == CrateState.SEASONAL && !crate.lifecycle.isOpenInSeason(clock())) {
            return CrateOpenEligibility(false, FailureReason.CRATE_OUT_OF_SEASON)
        }
        if (!player.hasPermission("${SlatePermissions.OPEN_CRATE_PREFIX}${crate.id}")) {
            return CrateOpenEligibility(false, FailureReason.MISSING_PERMISSION)
        }
        if (!hasRequiredPermissions(player, crate.requirements.permissions.open)) {
            return CrateOpenEligibility(false, FailureReason.MISSING_PERMISSION)
        }
        if (!WorldRestrictionUtil.isAllowed(player.world, crate.allowedWorlds)) {
            return CrateOpenEligibility(false, FailureReason.NOT_ALLOWED_WORLD)
        }
        val regionRequirements = crate.requirements.regions
        if (regionRequirements.allow.isNotEmpty() || regionRequirements.deny.isNotEmpty()) {
            regionFailure(regionRequirements, player.location)?.let { return CrateOpenEligibility(false, it) }
        }
        return CrateOpenEligibility(true)
    }

    /**
     * The reason [location] fails [requirements], or null when it passes. Region ids match ignoring case. A failed
     * lookup counts as no regions, so a deny list passes and an allow list fails with
     * [FailureReason.REGION_RESTRICTED]. The lookup may run on any thread. Call with a location read on the thread
     * that owns the player.
     */
    private fun regionFailure(requirements: CrateRegionRequirements, location: Location): FailureReason? {
        if (!regionAccessService.available) return FailureReason.WORLDGUARD_UNAVAILABLE
        val regions = regionAccessService.regionsAt(location)
        val covers = { id: String -> regions.any { it.equals(id, ignoreCase = true) } }
        if (requirements.deny.any(covers)) return FailureReason.REGION_RESTRICTED
        if (requirements.allow.isNotEmpty() && requirements.allow.none(covers)) return FailureReason.REGION_RESTRICTED
        return null
    }

    private fun hasRequiredPermissions(sender: CommandSender, required: Set<String>): Boolean =
        required.all { sender.hasPermission(it) }
}

