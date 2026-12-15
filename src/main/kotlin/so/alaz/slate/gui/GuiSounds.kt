package so.alaz.slate.gui

import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.scheduler.runOnPlayerThread

/**
 * Centralised sound feedback for GUI interactions.
 *
 * Volumes intentionally kept quiet (0.4) so menu spam doesn't drown out world audio.
 * Pitch differentiates intent (navigation vs success vs denied).
 *
 * May be called from any thread: the sound is played on the region thread owning the player, at once when the
 * calling thread owns it, and not at all when the player is gone. While Slate is not enabled it is played on the
 * calling thread.
 */
object GuiSounds {
    private const val VOLUME = 0.4f

    fun click(player: Player) = play(player, 1.0f) { Sound.UI_BUTTON_CLICK }

    fun navigate(player: Player) = play(player, 1.4f) { Sound.UI_BUTTON_CLICK }

    fun pageTurn(player: Player) = play(player, 1.0f) { Sound.ITEM_BOOK_PAGE_TURN }

    fun success(player: Player) = play(player, 1.2f) { Sound.ENTITY_EXPERIENCE_ORB_PICKUP }

    fun denied(player: Player) = play(player, 1.0f) { Sound.ENTITY_VILLAGER_NO }

    /** Plays the sound [sound] returns, read in the task that plays it. */
    private fun play(player: Player, pitch: Float, sound: () -> Sound) {
        val task = { player.playSound(player.location, sound(), SoundCategory.MASTER, VOLUME, pitch) }
        val scheduler = SlateAPI.scheduler()
        if (scheduler == null) task() else scheduler.runOnPlayerThread(player, task)
    }
}
