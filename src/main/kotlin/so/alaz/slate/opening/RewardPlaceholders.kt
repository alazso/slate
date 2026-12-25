package so.alaz.slate.opening

import java.util.UUID
import java.util.regex.Pattern
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.ComponentLike
import net.kyori.adventure.text.TextReplacementConfig
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.util.LogUtil

/**
 * The player [playerId], named [playerName], who won a prize of the crate [crateId], as the built-in placeholders of
 * a reward fill it in.
 */
data class RewardWinner(val playerId: UUID, val playerName: String, val crateId: String) {
    companion object {
        /** [player] as the winner of a prize of the crate [crateId]. */
        fun of(player: Player, crateId: String): RewardWinner = RewardWinner(player.uniqueId, player.name, crateId)
    }
}

/**
 * The placeholders of a reward's commands, messages, broadcast and delivered items.
 *
 * The built-in placeholders are filled in without PlaceholderAPI: `<player>` or `%player%` with the winner's name,
 * `<player_uuid>` or `%player_uuid%` with the winner's UUID, and `<crate>` or `%crate%` with the crate id. Every other
 * `%...%` is given to PlaceholderAPI, through Taffy's `Text`, in commands, messages, broadcasts and the lore of
 * delivered items, for the winner.
 *
 * What a placeholder gives is never read as MiniMessage or as part of a command: in a message or broadcast it is
 * inserted as plain text, and in an item name or lore as text with only its section-sign codes applied. In a command,
 * the winner's name is inserted without its whitespace and control characters, and a PlaceholderAPI value as
 * [commandValue] strips it, so each is at most one argument and never a flag.
 *
 * In a message or broadcast, a built-in placeholder inside a MiniMessage tag argument, such as a click value, is not
 * filled in: `<player>` stays as written there, and `%player%` is shown as `<player>`.
 */
internal object RewardPlaceholders {
    const val PLAYER = "player"
    const val PLAYER_UUID = "player_uuid"
    const val CRATE = "crate"

    private val NAMES = listOf(PLAYER, PLAYER_UUID, CRATE)
    private val SECTION_CODE = Regex("§[0-9a-fk-orx]", RegexOption.IGNORE_CASE)
    private val UNSAFE_IN_COMMAND = Regex("[^\\p{L}\\p{N}_.:,+\\-]")
    private val NUMBER = Regex("-\\p{N}+(?:[.,]\\p{N}+)*")
    private val ITEM_TOKEN = Pattern.compile("%[^%\\s]+%|<(?:player_uuid|player|crate)>")
    private val LEGACY = LegacyComponentSerializer.builder()
        .character(LegacyComponentSerializer.SECTION_CHAR)
        .hexColors()
        .build()
    private val MINI_MESSAGE = MiniMessage.miniMessage()

    /** The values of the built-in placeholders for [winner], by tag name. */
    fun values(winner: RewardWinner): Map<String, String> = mapOf(
        PLAYER to winner.playerName,
        PLAYER_UUID to winner.playerId.toString(),
        CRATE to winner.crateId,
    )

    /** [template] with each built-in `%name%` written as the MiniMessage tag `<name>`. */
    fun asTags(template: String): String = fillPercent(template) { token ->
        token.substring(1, token.length - 1).takeIf { it in NAMES }?.let { "<$it>" }
    }

    /**
     * [template], a reward command, with its built-in placeholders and the PlaceholderAPI placeholders that
     * [placeholderApi] resolves filled in. [placeholderApi] is given one `%...%` at a time and returns it unchanged
     * when it does not resolve it. The winner's name is inserted without its whitespace and control characters, and a
     * PlaceholderAPI value as [commandValue] gives it.
     */
    fun command(template: String, winner: RewardWinner, placeholderApi: (String) -> String): String {
        val values = values(winner)
        val percent = NAMES.fold(template) { current, name -> current.replace("<$name>", "%$name%") }
        return fillPercent(percent) { token ->
            val builtIn = values[token.substring(1, token.length - 1)]
            if (builtIn != null) {
                builtIn.filterNot { it.isWhitespace() || it.isISOControl() }
            } else {
                placeholderApi(token).takeIf { it != token }?.let(::commandValue)
            }
        }
    }

    /**
     * [value], a PlaceholderAPI value, as it is inserted into a command: without its section-sign codes and
     * MiniMessage tags, then without every character that is not a letter, a digit or one of `_ . : , + -`, and
     * without its leading `-` signs unless it is a negative number. The result may be empty.
     */
    fun commandValue(value: String): String {
        val kept = UNSAFE_IN_COMMAND.replace(MINI_MESSAGE.stripTags(SECTION_CODE.replace(value, "")), "")
        return if (NUMBER.matches(kept)) kept else kept.trimStart('-')
    }

    /**
     * Fills in the built-in placeholders of the name and lore of [stack], and the PlaceholderAPI placeholders that
     * [placeholderApi] resolves in its lore, as [command] describes [placeholderApi]. A value is inserted as text,
     * with only its section-sign codes applied. Returns [stack], changed in place. Call on the thread that owns the
     * winner when [placeholderApi] reads PlaceholderAPI.
     */
    fun item(stack: ItemStack, winner: RewardWinner, placeholderApi: ((String) -> String)?): ItemStack {
        if (!stack.hasItemMeta()) return stack
        val meta = stack.itemMeta ?: return stack
        val values = values(winner)
        var changed = false
        val names = TextReplacementConfig.builder().match(ITEM_TOKEN).replacement { match, original ->
            builtIn(match.group(), values) ?: original
        }.build()
        val lines = TextReplacementConfig.builder().match(ITEM_TOKEN).replacement { match, original ->
            val token = match.group()
            builtIn(token, values)
                ?: placeholderApi?.takeIf { token.startsWith("%") }?.invoke(token)?.takeIf { it != token }?.let(LEGACY::deserialize)
                ?: original
        }.build()
        meta.displayName()?.let { name ->
            val filled = name.replaceText(names)
            if (filled != name) {
                meta.displayName(filled)
                changed = true
            }
        }
        if (meta.hasItemName()) {
            val name = meta.itemName()
            val filled = name.replaceText(names)
            if (filled != name) {
                meta.itemName(filled)
                changed = true
            }
        }
        meta.lore()?.let { lore ->
            val filled = lore.map { it.replaceText(lines) }
            if (filled != lore) {
                meta.lore(filled)
                changed = true
            }
        }
        if (changed) stack.itemMeta = meta
        return stack
    }

    /**
     * [stack] as [item] fills it in for [player], or [stack] unchanged when filling it in throws, which is logged.
     * Call on the thread that owns [player].
     */
    fun itemFor(stack: ItemStack, player: Player, winner: RewardWinner): ItemStack = try {
        item(stack, winner, placeholderApi(player))
    } catch (failure: Exception) {
        LogUtil.warn("Could not fill in the placeholders of a reward item for ${winner.playerName}: $failure")
        stack
    }

    /**
     * What PlaceholderAPI gives for one `%...%` for [player], through Slate's text, or the placeholder unchanged while
     * Slate is not enabled. Call on the thread that owns [player].
     */
    fun placeholderApi(player: Player): (String) -> String = { token ->
        SlateAPI.messages()?.placeholder(token, player) ?: token
    }

    /** Sends [template], a rendered message of a prize, to [player] with the built-in placeholders of [winner]. */
    fun sendMessage(player: Player, template: String, winner: RewardWinner) {
        SlateAPI.messages()?.sendTemplate(player, asTags(template), values(winner))
    }

    /**
     * Sends [template], the rendered broadcast of a prize, to every player online and the console, with
     * `broadcast-prefix` in front, the built-in placeholders of [winner] and its PlaceholderAPI placeholders filled in
     * for [player]. Call on the thread that owns [player].
     */
    fun broadcast(player: Player, template: String, winner: RewardWinner) {
        SlateAPI.messages()?.broadcast(player, asTags(template), values(winner))
    }

    /** The reward command [command] for [player] as [command] fills it in. Call on the thread that owns [player]. */
    fun commandFor(command: String, player: Player, winner: RewardWinner): String =
        command(command, winner, placeholderApi(player))

    /** The value of [token], a built-in `%name%` or `<name>`, as text, or null when it is not built in. */
    private fun builtIn(token: String, values: Map<String, String>): ComponentLike? =
        values[token.substring(1, token.length - 1)]?.let { Component.text(it) }

    /**
     * [input] with each run between two `%` signs that [fill] gives a value for replaced with that value. A run
     * [fill] gives null for stays as written, and its closing `%` may open the next run. A value is never read again.
     */
    private fun fillPercent(input: String, fill: (String) -> String?): String {
        var open = input.indexOf('%')
        if (open < 0) return input
        val out = StringBuilder(input.length)
        var copied = 0
        while (open >= 0) {
            val close = input.indexOf('%', open + 1)
            if (close < 0) break
            val value = if (close == open + 1) null else fill(input.substring(open, close + 1))
            if (value == null) {
                open = close
                continue
            }
            out.append(input, copied, open).append(value)
            copied = close + 1
            open = input.indexOf('%', copied)
        }
        return out.append(input, copied, input.length).toString()
    }
}
