package so.alaz.slate.gui.editor

import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.gui.GuiClickContext

internal object EditorPromptSupport {
    /** Shows [prompt], written in Slate's code, to the clicking player and waits for the next line they type. */
    suspend fun prompt(
        context: GuiClickContext,
        prompt: String,
    ): String? {
        val plugin = SlateAPI.plugin()
        val scheduler = SlateAPI.scheduler()
        if (plugin == null || scheduler == null) {
            CommandMessages.raw(context.player, "<red>Slate is not initialized.</red>", withPrefix = true)
            return null
        }
        CommandMessages.raw(context.player, "<yellow>$prompt</yellow>", withPrefix = true)
        val input = ChatInputHandler(plugin, scheduler).awaitChatInput(context.player)
        if (input == null) {
            CommandMessages.raw(context.player, "<gray>Input cancelled or timed out.</gray>", withPrefix = true)
        }
        return input
    }
}
