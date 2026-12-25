package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.tree.LiteralCommandNode
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.bukkit.command.CommandSender
import so.alaz.slate.admin.AdminActions
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.CommandHelpers

/**
 * `/slate reload`, which reloads through [AdminActions.reloadOnGlobalThread] and reports the result once it ends, with
 * [reportConfig], or logs the error and tells the sender when the reload throws.
 */
object ReloadCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("reload")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_RELOAD))
            .executes { context ->
                val sender = context.source.sender
                val plugin = SlateAPI.plugin()
                val scope = SlateAPI.pluginScope()
                if (plugin == null || scope == null) {
                    CommandMessages.notInitialized(sender)
                    return@executes 0
                }
                scope.launch {
                    val result = try {
                        AdminActions.reloadOnGlobalThread(plugin.globalDispatcher)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        LogUtil.error("command.reload", "/slate reload failed", failure)
                        CommandMessages.chat(sender, MessageKeys.RELOAD_FAILED)
                        return@launch
                    }
                    report(sender, result)
                }
                Command.SINGLE_SUCCESS
            }
            .build()

    private fun report(sender: CommandSender, result: AdminActions.ReloadResult) {
        val summary = result.crateSummary
        if (summary == null) {
            CommandMessages.notInitialized(sender)
            return
        }
        val configState = if (result.configValid) "config=ok" else "config=retained-last-good"
        CommandMessages.chat(
            sender,
            MessageKeys.RELOAD_COMPLETE,
            mapOf(
                "updated" to summary.filesUpdated,
                "retained" to result.retained,
                "failed" to summary.filesFailed,
                "removed" to summary.filesRemoved,
                "activeCrates" to summary.cratesLoaded,
                "configState" to configState,
                "failedFiles" to result.failedFiles.take(3).joinToString(", "),
            ),
        )
        reportConfig(sender, result)
    }

    /**
     * Tells [sender] what the reload of `config.yml` in [result] left: the failure line of
     * [AdminActions.ReloadResult.configFailure] when the settings in effect stayed, and the keys of
     * [AdminActions.ReloadResult.restartPending], which wait for a restart.
     */
    internal fun reportConfig(sender: CommandSender, result: AdminActions.ReloadResult) {
        result.configFailure?.let { line ->
            CommandMessages.chat(sender, MessageKeys.RELOAD_CONFIG_FAILED, mapOf("line" to line))
        }
        if (result.restartPending.isNotEmpty()) {
            CommandMessages.chat(
                sender,
                MessageKeys.RELOAD_RESTART_PENDING,
                mapOf("keys" to result.restartPending.joinToString(", ")),
            )
        }
    }
}
