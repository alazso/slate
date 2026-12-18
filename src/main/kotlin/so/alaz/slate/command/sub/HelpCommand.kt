package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.CommandNode
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import net.kyori.adventure.text.Component
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.platform.CommandHelpers

/**
 * `/slate help [page]`: lists, a page at a time, the commands below the `/slate` node that the sender may run, read
 * from the command tree each time it runs.
 */
object HelpCommand {
    /** The text in front of every usage the help lists. */
    const val PREFIX = "/slate"

    private const val PAGE_SIZE = 8

    /** The `help` node, which lists the commands below the node [root] returns, the node it is registered under. */
    fun node(root: () -> CommandNode<CommandSourceStack>): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("help")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_HELP))
            .executes { context -> execute(context.source, root(), 1) }
            .then(
                Commands.argument("page", IntegerArgumentType.integer(1))
                    .executes { context ->
                        execute(context.source, root(), IntegerArgumentType.getInteger(context, "page"))
                    },
            )
            .build()

    /**
     * The commands below [root] that [source] may run, in the order the tree holds them. A node is listed only when
     * its requirement and that of every node between it and [root] pass for [source].
     *
     * An entry ends at the first node of its path that runs a command, and its usage is [PREFIX], the usage text of
     * each node along the path, then that of the nodes below the last one: in brackets, as optional, and separated by
     * `|` when there are several. Below a node that runs no command, a single child follows it, and several are shown
     * as alternatives in parentheses. A node on the path that runs no command and has several children starts one
     * entry for each child instead.
     */
    internal fun entries(root: CommandNode<CommandSourceStack>, source: CommandSourceStack): List<HelpEntry> {
        val entries = mutableListOf<HelpEntry>()
        usable(root, source).forEach { collect(it, source, listOf(PREFIX), emptyList(), entries) }
        return entries
    }

    private fun collect(
        node: CommandNode<CommandSourceStack>,
        source: CommandSourceStack,
        before: List<String>,
        path: List<String>,
        into: MutableList<HelpEntry>,
    ) {
        val names = if (node is LiteralCommandNode) path + node.literal else path
        if (node.command != null) {
            into += HelpEntry((before + commandUsage(node, source)).joinToString(" "), names)
            return
        }
        usable(node, source).forEach { collect(it, source, before + node.usageText, names, into) }
    }

    /** The usage of [node], which runs a command, then the usages below it that [source] may use, as optional. */
    private fun commandUsage(node: CommandNode<CommandSourceStack>, source: CommandSourceStack): String {
        val below = usable(node, source).mapNotNull { usage(it, source) }
        return if (below.isEmpty()) node.usageText else "${node.usageText} [${below.joinToString("|")}]"
    }

    /** The usage of [node] and the nodes below it that [source] may use, or null when none of them runs a command. */
    private fun usage(node: CommandNode<CommandSourceStack>, source: CommandSourceStack): String? {
        if (node.command != null) return commandUsage(node, source)
        val below = usable(node, source).mapNotNull { usage(it, source) }
        return when (below.size) {
            0 -> null
            1 -> "${node.usageText} ${below.single()}"
            else -> "${node.usageText} (${below.joinToString("|")})"
        }
    }

    private fun usable(node: CommandNode<CommandSourceStack>, source: CommandSourceStack): List<CommandNode<CommandSourceStack>> =
        node.children.filter { it.canUse(source) }

    private fun execute(source: CommandSourceStack, root: CommandNode<CommandSourceStack>, requestedPage: Int): Int {
        val sender = source.sender
        val messages = SlateAPI.messages()
        if (messages == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        val visible = entries(root, source)
        if (visible.isEmpty()) {
            CommandMessages.chat(sender, MessageKeys.HELP_EMPTY)
            return Command.SINGLE_SUCCESS
        }

        val totalPages = ((visible.size - 1) / PAGE_SIZE) + 1
        val page = requestedPage.coerceIn(1, totalPages)
        if (page != requestedPage) {
            CommandMessages.chat(
                sender,
                MessageKeys.HELP_PAGE_INVALID,
                mapOf("page" to requestedPage, "resolvedPage" to page),
            )
        }

        val start = (page - 1) * PAGE_SIZE
        val end = minOf(start + PAGE_SIZE, visible.size)

        CommandMessages.chat(
            sender,
            MessageKeys.HELP_HEADER,
            mapOf("page" to page, "totalPages" to totalPages),
        )
        visible.subList(start, end).forEach { entry ->
            val key = entry.descriptionKey
            val description = if (messages.has(key)) messages.render(key) else Component.empty()
            CommandMessages.chat(
                sender,
                MessageKeys.HELP_LINE,
                mapOf("command" to entry.usage, "description" to description),
            )
        }
        if (page < totalPages) {
            CommandMessages.chat(
                sender,
                MessageKeys.HELP_FOOTER,
                mapOf("nextPage" to (page + 1)),
            )
        }
        return Command.SINGLE_SUCCESS
    }
}

/**
 * One line of `/slate help`: the [usage] of a command, and the [path] of literal names below `/slate` that leads to
 * it.
 */
internal data class HelpEntry(val usage: String, val path: List<String>) {
    /** The key of the command's description in the locale files. */
    val descriptionKey: String
        get() = MessageKeys.HELP_COMMAND_PREFIX + path.joinToString(".")
}
