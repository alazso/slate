package so.alaz.slate.opening

import org.bukkit.entity.Player
import so.alaz.slate.crate.CrateAnimationConfig
import so.alaz.slate.crate.Prize

/** How the animation of an opening ended. */
enum class AnimationEnd {
    /** The animation ran to its end, was ended early while the player stayed, or was not shown. */
    FINISHED,

    /** The player quit or was kicked while the animation ran. */
    PLAYER_LEFT,
}

/** Shows the animation of an opening to its player. */
fun interface OpeningAnimator {
    /**
     * Shows [player] the animation [animationConfig] of crate [crateId] landing on [prize] among [decoys], and
     * suspends until it ends. Returns [AnimationEnd.PLAYER_LEFT] when the player quit or was kicked while it ran, and
     * [AnimationEnd.FINISHED] otherwise.
     */
    suspend fun playAnimation(
        player: Player,
        crateId: String,
        animationConfig: CrateAnimationConfig,
        prize: Prize,
        decoys: List<Prize>,
    ): AnimationEnd
}
