package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.launch
import org.bukkit.command.CommandSender
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.storage.Dialect

/**
 * `/slate backup`: copies the running SQLite database with [AdminActions.backup], in the plugin's coroutine scope, and
 * tells the sender the file of the copy. On MySQL, MariaDB and PostgreSQL it tells the sender to use the database
 * server's own tools and returns 0.
 */
object BackupCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("backup")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_BACKUP))
            .executes { context -> backup(context.source.sender) }
            .build()

    private fun backup(sender: CommandSender): Int {
        val storage = SlateAPI.plugin()?.storageService
        val scope = SlateAPI.pluginScope()
        if (storage == null || scope == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        if (storage.dialect != Dialect.SQLITE) {
            CommandMessages.chat(sender, MessageKeys.BACKUP_SERVER_DATABASE, mapOf("database" to storage.databaseName))
            return 0
        }
        scope.launch {
            when (val result = AdminActions.backup(storage)) {
                is AdminActions.BackupResult.Created ->
                    CommandMessages.chat(sender, MessageKeys.BACKUP_CREATED, mapOf("file" to result.file.fileName))
                is AdminActions.BackupResult.ServerDatabase ->
                    CommandMessages.chat(sender, MessageKeys.BACKUP_SERVER_DATABASE, mapOf("database" to result.database))
                is AdminActions.BackupResult.Failed -> CommandMessages.chat(sender, MessageKeys.BACKUP_FAILED)
            }
        }
        return Command.SINGLE_SUCCESS
    }
}
