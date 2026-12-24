package so.alaz.slate.command.sub

import com.mojang.brigadier.suggestion.Suggestions
import com.mojang.brigadier.suggestion.SuggestionsBuilder
import java.util.concurrent.CompletableFuture
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import so.alaz.slate.api.SlateAPI
import so.alaz.taffy.platform.CommandHelpers

/** The candidates Slate's command arguments suggest through [CommandHelpers.suggest]. */
internal object CommandCandidates {
    /** The flags of `/slate key take` and `set`. `--reason` ends with the space before its text. */
    val KEY_MUTATION_FLAGS = listOf("--virtual", "--physical", "--silent", "--reason ")

    /** The flags of `/slate key give`. `--transaction` and `--reason` end with the space before their value. */
    val KEY_GIVE_FLAGS = listOf("--virtual", "--physical", "--silent", "--transaction ", "--reason ")

    /** The flags of `/slate key clear`. `--reason` ends with the space before its text. */
    val KEY_CLEAR_FLAGS = listOf("--confirm", "--reason ")

    /** The ids of the loaded crates, sorted, or none before Slate has enabled. */
    fun crateIds(): List<String> =
        SlateAPI.crateManager()?.all().orEmpty().map { it.id }.distinct().sorted()

    /**
     * The names of the online players [sender] can see, sorted. A sender that is not a player sees every online
     * player.
     */
    fun playerNames(sender: CommandSender): List<String> {
        val viewer = sender as? Player
        return Bukkit.getOnlinePlayers()
            .filter { viewer == null || viewer.canSee(it) }
            .map { it.name }
            .sorted()
    }

    /**
     * Suggests the [flags] that start with the last word typed in a greedy flags argument. Each suggestion replaces
     * that word alone, so the flags typed before it stay.
     */
    fun suggestFlags(builder: SuggestionsBuilder, flags: Collection<String>): CompletableFuture<Suggestions> {
        val word = builder.start + builder.remaining.lastIndexOf(' ') + 1
        return CommandHelpers.suggest(builder.createOffset(word), flags)
    }
}
