package so.alaz.slate.crate

import org.bukkit.command.CommandSender
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.opening.FailureReason

/** Why a sender may not preview a crate. */
sealed interface PreviewRefusal {
    /** The sender lacks [SlatePermissions.PLAYER_PREVIEW], or `slate.preview.<crate>` is set to false for it. */
    data object Forbidden : PreviewRefusal

    /** [CrateEligibilityService.canPreview] refused the preview for [reason]. */
    data class Ineligible(val reason: FailureReason) : PreviewRefusal
}

object CratePreviewAccess {
    /**
     * Why [sender] may not preview [crate], or null when it may. Checks [SlatePermissions.PLAYER_PREVIEW], then
     * `slate.preview.<crate>` through [SlatePermissions.mayPreviewCrate], then [CrateEligibilityService.canPreview] of
     * [eligibility], and stops at the first that refuses. Reads the permissions of [sender], so call on the thread
     * that owns it.
     */
    fun refusal(sender: CommandSender, crate: CrateDefinition, eligibility: CrateEligibilityService): PreviewRefusal? {
        if (
            !sender.hasPermission(SlatePermissions.PLAYER_PREVIEW) ||
            !SlatePermissions.mayPreviewCrate(sender, crate.id)
        ) {
            return PreviewRefusal.Forbidden
        }
        val eligible = eligibility.canPreview(sender, crate)
        if (eligible.allowed) return null
        return PreviewRefusal.Ineligible(eligible.failureReason ?: FailureReason.CANCELLED_BY_EVENT)
    }
}
