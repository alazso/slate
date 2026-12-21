package so.alaz.slate.command.sub

import java.util.UUID
import org.bukkit.Bukkit

/** Finds the UUID of a player name the server has not cached, as for a player who has never joined. */
internal fun interface PlayerLookup {
    /**
     * The UUID of the player named [name], or null when none is found. Blocks while it looks the name up, so call off
     * the server and region threads.
     */
    fun uuidOf(name: String): UUID?

    companion object {
        private val PLAYER_NAME = Regex("[A-Za-z0-9_]{1,16}")

        /** Whether [text] has the form of a Minecraft player name, 1 to 16 letters, digits or underscores. */
        fun isPlayerName(text: String): Boolean = PLAYER_NAME.matches(text)

        /**
         * Completes a Paper profile of the name: in online mode, or behind a proxy in online mode, through the server's
         * profile cache and then the Mojang API, and otherwise as the offline UUID of the name.
         */
        val PAPER = PlayerLookup { name ->
            val profile = Bukkit.createProfile(name)
            if (profile.complete(false)) profile.id else null
        }
    }
}
