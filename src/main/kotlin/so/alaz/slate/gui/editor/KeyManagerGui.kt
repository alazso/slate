package so.alaz.slate.gui.editor

import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.inventory.ClickType
import org.bukkit.inventory.ItemStack
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.sub.CommandMessages
import so.alaz.slate.gui.GuiClickContext
import so.alaz.slate.gui.GuiService
import so.alaz.slate.gui.GuiSession
import so.alaz.slate.gui.GuiSlot
import so.alaz.slate.gui.GuiSounds
import so.alaz.slate.gui.GuiText
import so.alaz.slate.gui.GuiTitle
import so.alaz.slate.gui.SlateGui
import so.alaz.slate.gui.StaticSlot
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.KeyGiveSource
import so.alaz.slate.util.LogUtil
import so.alaz.taffy.platform.CommandHelpers
import so.alaz.taffy.platform.SkullBuilder

/**
 * Admin Key Manager.
 *
 *   - Slot 10: player selector (asks for a name or UUID, resolved through Taffy's CommandHelpers.target)
 *   - Slot 12: crate selector (left-click cycles forwards, right-click cycles backwards)
 *   - Slots 19/21/23/25: give/take/set/clear actions (each but clear asks for an amount)
 *   - Slot 31: live balance for the selected player+crate
 *   - Slot 40: back
 *
 * All mutations go through `keyService` directly, so the GUI shares the same code path as `/sla key`. The player
 * selector shows the selected player's head once [head] has looked up its skin, and is drawn again then.
 */
class KeyManagerGui internal constructor(
    private val backFactory: ((Player) -> SlateGui)?,
    private val head: ManagedPlayerHead,
) : SlateGui(
    title = GuiTitle.message(MessageKeys.GUI_KEY_MANAGER_TITLE),
    rows = 5,
) {
    constructor(backFactory: ((Player) -> SlateGui)? = { AdminPanelGui() }) :
        this(backFactory, ManagedPlayerHead { SlateAPI.plugin()?.skulls })

    private var selectedPlayerId: UUID? = null
    private var selectedPlayerName: String? = null
    private var crateIndex: Int = 0
    private var balanceCache: Int = 0

    override suspend fun onBeforeOpen(player: Player) {
        val border = StaticSlot(blank())
        fillBorder(border)

        val crates = SlateAPI.crateManager()?.all()?.sortedBy { it.id } ?: emptyList()
        if (crates.isEmpty()) {
            slot(22, emptyTile())
            slot(40, backTile())
            return
        }
        if (crateIndex >= crates.size) crateIndex = 0
        val crate = crates[crateIndex]
        val keyService = SlateAPI.keyService()
        val playerId = selectedPlayerId
        balanceCache = if (playerId != null && keyService != null) keyService.getVirtualKeys(playerId, crate.id) else 0

        slot(10, playerTile())
        slot(12, crateTile(crate.id))
        slot(19, mutationTile(Material.LIME_DYE, MessageKeys.GUI_KEY_MANAGER_GIVE_NAME, MessageKeys.GUI_KEY_MANAGER_GIVE_LORE, MutationKind.GIVE))
        slot(21, mutationTile(Material.YELLOW_DYE, MessageKeys.GUI_KEY_MANAGER_TAKE_NAME, MessageKeys.GUI_KEY_MANAGER_TAKE_LORE, MutationKind.TAKE))
        slot(23, mutationTile(Material.ORANGE_DYE, MessageKeys.GUI_KEY_MANAGER_SET_NAME, MessageKeys.GUI_KEY_MANAGER_SET_LORE, MutationKind.SET))
        slot(25, mutationTile(Material.RED_DYE, MessageKeys.GUI_KEY_MANAGER_CLEAR_NAME, MessageKeys.GUI_KEY_MANAGER_CLEAR_LORE, MutationKind.CLEAR))
        slot(31, balanceTile(crate.id))
        slot(40, backTile())
    }

    override suspend fun onClick(context: GuiClickContext, session: GuiSession, slot: GuiSlot?) {
        super.onClick(context, session, slot)
        if (session.closeRequested) return
        rebuild(context.player)
    }

    private fun fillBorder(border: StaticSlot) {
        val sz = rows * 9
        for (i in 0 until 9) slot(i, border)
        for (i in (sz - 9) until sz) slot(i, border)
        for (y in 1 until rows - 1) {
            slot(y * 9, border)
            slot((y * 9) + 8, border)
        }
    }

    private fun blank(): ItemStack {
        val item = ItemStack(Material.GRAY_STAINED_GLASS_PANE)
        item.editMeta { meta -> meta.displayName(net.kyori.adventure.text.Component.empty()) }
        return item
    }

    private fun playerTile(): StaticSlot {
        val item = selectedPlayerId?.let(head::of) ?: ItemStack(Material.PLAYER_HEAD)
        val name = selectedPlayerName ?: "—"
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_KEY_MANAGER_PLAYER_NAME, mapOf("player" to name)))
            meta.lore(GuiText.lore(MessageKeys.GUI_KEY_MANAGER_PLAYER_LORE))
        }
        return StaticSlot(item) { context ->
            val raw = EditorPromptSupport.prompt(
                context,
                "messages.gui.ask.key_manager.player",
                initial = selectedPlayerName.orEmpty(),
            ) { text ->
                if (CommandHelpers.target(Bukkit.getServer(), text) == null) {
                    GuiText.component(MessageKeys.KEYS_PLAYER_NOT_FOUND)
                } else {
                    null
                }
            } ?: return@StaticSlot
            val target = CommandHelpers.target(Bukkit.getServer(), raw.trim())
            if (target == null) {
                GuiSounds.denied(context.player)
                CommandMessages.chat(context.player, MessageKeys.KEYS_PLAYER_NOT_FOUND)
            } else {
                selectedPlayerId = target.uniqueId
                selectedPlayerName = target.name ?: raw.trim()
                head.lookUp(target.uniqueId) { redraw() }
                GuiSounds.click(context.player)
            }
        }
    }

    /**
     * Draws this menu again where it is open, which after an ask is the inventory [GuiService] opened it in again,
     * not the one of the click.
     */
    private fun redraw() {
        SlateAPI.guiService()?.refreshOpen { it === this }
    }

    private fun crateTile(crateId: String): StaticSlot {
        val item = ItemStack(Material.CHEST)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_KEY_MANAGER_CRATE_NAME, mapOf("crate" to crateId)))
            meta.lore(GuiText.lore(MessageKeys.GUI_KEY_MANAGER_CRATE_LORE))
        }
        return StaticSlot(item) { context ->
            val crates = SlateAPI.crateManager()?.all()?.sortedBy { it.id } ?: return@StaticSlot
            crateIndex = if (context.clickType == ClickType.RIGHT) {
                ((crateIndex - 1) + crates.size) % crates.size
            } else {
                (crateIndex + 1) % crates.size
            }
            GuiSounds.click(context.player)
        }
    }

    private fun mutationTile(material: Material, nameKey: String, loreKey: String, kind: MutationKind): StaticSlot {
        val item = ItemStack(material)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(nameKey))
            meta.lore(GuiText.lore(loreKey))
        }
        return StaticSlot(item) { context -> performMutation(context, kind) }
    }

    private suspend fun performMutation(context: GuiClickContext, kind: MutationKind) {
        val playerId = selectedPlayerId
        if (playerId == null) {
            GuiSounds.denied(context.player)
            CommandMessages.raw(context.player, "<red>Select a player first.</red>", withPrefix = true)
            return
        }
        val crates = SlateAPI.crateManager()?.all()?.sortedBy { it.id } ?: return
        if (crates.isEmpty()) return
        val crate = crates[crateIndex]
        val crateId = crate.id
        val keyService = SlateAPI.keyService() ?: return
        val playerName = selectedPlayerName

        val amount = when (val question = kind.questionKey) {
            null -> 0
            else -> {
                EditorPromptSupport.promptValue(
                    context,
                    question,
                    MessageKeys.GUI_ASK_NUMBER_INVALID,
                    mapOf("crate" to crateId),
                    initial = if (kind == MutationKind.SET) balanceCache.toString() else "",
                ) { raw -> raw.trim().toIntOrNull()?.takeIf { kind != MutationKind.GIVE || it > 0 } } ?: return
            }
        }

        val result = runCatching {
            when (kind) {
                MutationKind.GIVE -> {
                    val keyGives = checkNotNull(SlateAPI.plugin()?.keyGives) { "Slate is not initialized" }
                    keyGives.giveVirtual(playerId, playerName, crate, amount, silent = true, KeyGiveSource.EDITOR)
                }
                MutationKind.TAKE -> keyService.takeVirtualKeys(playerId, crateId, amount)
                MutationKind.SET -> keyService.setVirtualKeys(playerId, crateId, amount)
                MutationKind.CLEAR -> keyService.setVirtualKeys(playerId, crateId, 0)
            }
        }.onFailure {
            if (it !is CancellationException) {
                LogUtil.error("storage", "Failed to ${kind.label.lowercase()} virtual keys of crate $crateId", it)
            }
        }
        val finalAmount = runCatching { keyService.getVirtualKeys(playerId, crateId) }
            .onFailure {
                if (it !is CancellationException) {
                    LogUtil.error("storage", "Failed to read virtual keys of crate $crateId", it)
                }
            }
            .getOrDefault(0)
        CommandMessages.dispatchForSender(context.player) {
            result.onSuccess {
                GuiSounds.success(context.player)
                CommandMessages.chat(
                    context.player,
                    MessageKeys.GUI_KEY_MANAGER_RESULT,
                    mapOf("action" to kind.label, "result" to "$crateId now $finalAmount"),
                )
            }.onFailure { err ->
                GuiSounds.denied(context.player)
                CommandMessages.chat(
                    context.player,
                    MessageKeys.KEYS_OPERATION_FAILED,
                    mapOf("operation" to kind.label.lowercase(), "error" to (err.message ?: "error")),
                )
            }
        }
    }

    private fun balanceTile(crateId: String): StaticSlot {
        val item = ItemStack(Material.PAPER)
        val placeholders = mapOf(
            "player" to (selectedPlayerName ?: "—"),
            "crate" to crateId,
            "amount" to balanceCache,
        )
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_KEY_MANAGER_BALANCE_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_KEY_MANAGER_BALANCE_LORE, placeholders))
        }
        return StaticSlot(item)
    }

    private fun emptyTile(): StaticSlot {
        val item = ItemStack(Material.BARRIER)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.COMMON_UNKNOWN_CRATE, mapOf("crate" to "none")))
        }
        return StaticSlot(item)
    }

    private fun backTile(): StaticSlot {
        val factory = backFactory
        val item = ItemStack(Material.ARROW)
        item.editMeta { meta ->
            meta.displayName(GuiText.component(MessageKeys.GUI_CONTROL_BACK_NAME))
            meta.lore(GuiText.lore(MessageKeys.GUI_CONTROL_BACK_LORE))
        }
        return StaticSlot(item) { context ->
            GuiSounds.navigate(context.player)
            if (factory != null) SlateAPI.guiService()?.openGui(context.player, factory(context.player))
            else context.session.closeRequested = true
        }
    }

    /** A change of a player's virtual keys, with the key of the question that asks its amount, or null for none. */
    private enum class MutationKind(val label: String, val questionKey: String?) {
        GIVE("Give", "messages.gui.ask.key_manager.give"),
        TAKE("Take", "messages.gui.ask.key_manager.take"),
        SET("Set", "messages.gui.ask.key_manager.set"),
        CLEAR("Clear", null),
    }
}

/**
 * The head of the player a [KeyManagerGui] manages, built by [SkullBuilder.fromUuid] with the player's skin. The
 * lookup runs on the executor of the [SkullBuilder] [skulls] gives, or not at all when it gives none. Thread-safe.
 */
internal class ManagedPlayerHead(private val skulls: () -> SkullBuilder?) {
    @Volatile
    private var wanted: UUID? = null

    @Volatile
    private var looked: Pair<UUID, ItemStack>? = null

    /** A copy of the head of [playerId], or null until its lookup has completed. */
    fun of(playerId: UUID): ItemStack? = looked?.takeIf { it.first == playerId }?.second?.clone()

    /**
     * Starts the lookup of the head of [playerId] in place of any lookup before. When it completes, unless another
     * lookup started since, [of] gives the head, and [redraw] runs on the thread that completed it if this call has
     * returned by then. A lookup that completes within this call, as one of a cached skin does, runs no [redraw], so
     * the caller draws the head. A lookup that completes exceptionally leaves no head.
     */
    fun lookUp(playerId: UUID, redraw: () -> Unit) {
        wanted = playerId
        val builder = skulls() ?: return
        val settled = AtomicBoolean()
        builder.fromUuid(playerId).thenAccept { built ->
            if (wanted != playerId) return@thenAccept
            looked = playerId to built
            if (!settled.compareAndSet(false, true)) redraw()
        }
        settled.compareAndSet(false, true)
    }
}
