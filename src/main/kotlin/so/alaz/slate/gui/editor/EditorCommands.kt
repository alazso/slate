package so.alaz.slate.gui.editor

import org.bukkit.entity.Player
import so.alaz.slate.scheduler.runForPlayer
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.EntityUnavailableException

/** The `/slate` commands the crate editor runs as the clicking player. */
internal object EditorCommands {
    /** The command that rolls the crate [crateId] [rolls] times and lists how often each prize came up. */
    fun simulate(crateId: String, rolls: Int): String = "slate crate simulate $crateId $rolls"

    /** The command that lists the chance of each prize of the crate [crateId]. */
    fun chances(crateId: String): String = "slate crate chances $crateId"

    /**
     * Runs [command] as [player] on the region thread owning [player] through [runForPlayer] on [dispatcher]. Returns
     * what [Player.performCommand] returns, or false when the player's thread takes no task.
     */
    suspend fun perform(dispatcher: Dispatcher, player: Player, command: String): Boolean =
        try {
            dispatcher.runForPlayer(player) { player.performCommand(command) }
        } catch (_: EntityUnavailableException) {
            false
        }
}
