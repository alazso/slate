package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.launch
import org.bukkit.command.CommandSender
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.BackupFiles
import so.alaz.slate.storage.RestoreResult
import so.alaz.slate.storage.TaffyStorage
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.storage.Dialect

/**
 * `/slate restore <backupFile>`: restores the SQLite database from a file of the backups folder that
 * [BackupFiles.choose] accepts, with [AdminActions.restore], in the plugin's coroutine scope. It suggests the names of
 * those files. It tells the sender that the restore started once it has begun, and then its outcome. On MySQL, MariaDB
 * and PostgreSQL it tells the sender to use the database server's own tools and returns 0.
 */
object RestoreCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("restore")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_RESTORE))
            .then(
                Commands.argument("backupFile", StringArgumentType.greedyString())
                    .suggests { _, builder ->
                        val storage = SlateAPI.plugin()?.storageService
                        val names = if (storage?.dialect == Dialect.SQLITE) BackupFiles.names(storage.backupFolder) else emptyList()
                        CommandHelpers.suggest(builder, names)
                    }
                    .executes { context ->
                        restore(context.source.sender, StringArgumentType.getString(context, "backupFile"))
                    },
            )
            .build()

    private fun restore(sender: CommandSender, name: String): Int {
        val storage = SlateAPI.plugin()?.storageService
        val scope = SlateAPI.pluginScope()
        if (storage == null || scope == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        if (storage.dialect != Dialect.SQLITE) {
            CommandMessages.chat(sender, MessageKeys.RESTORE_SERVER_DATABASE, mapOf("database" to storage.databaseName))
            return 0
        }
        scope.launch { restore(sender, storage, name) }
        return Command.SINGLE_SUCCESS
    }

    private suspend fun restore(sender: CommandSender, storage: TaffyStorage, name: String) {
        val file = mapOf("file" to name)
        val backup = when (val choice = BackupFiles.choose(storage.backupFolder, name)) {
            is BackupFiles.Choice.Accepted -> choice.file
            is BackupFiles.Choice.Refused -> {
                CommandMessages.chat(sender, refusalKey(choice.reason), file)
                return
            }
        }
        val result = AdminActions.restore(storage, backup, SlateAPI.anchorService(), SlateAPI.displayService()) {
            CommandMessages.chat(sender, MessageKeys.RESTORE_STARTED, file)
        }
        when (result) {
            is RestoreResult.Restored -> CommandMessages.chat(
                sender,
                MessageKeys.RESTORE_RESTORED,
                file + ("previous" to result.previous.fileName),
            )
            is RestoreResult.Busy -> CommandMessages.chat(sender, MessageKeys.RESTORE_BUSY)
            is RestoreResult.NotRestored -> CommandMessages.chat(sender, MessageKeys.RESTORE_NOT_RESTORED, file)
            is RestoreResult.Stopped -> CommandMessages.chat(sender, MessageKeys.RESTORE_STOPPED, file)
        }
    }

    private fun refusalKey(reason: BackupFiles.Refusal): String = when (reason) {
        BackupFiles.Refusal.OUTSIDE_BACKUPS -> MessageKeys.RESTORE_OUTSIDE_BACKUPS
        BackupFiles.Refusal.NOT_A_BACKUP -> MessageKeys.RESTORE_NOT_A_BACKUP
        BackupFiles.Refusal.MISSING -> MessageKeys.RESTORE_BACKUP_MISSING
        BackupFiles.Refusal.NOT_SQLITE -> MessageKeys.RESTORE_NOT_SQLITE
    }
}
