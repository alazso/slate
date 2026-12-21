package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.StringArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.event.HoverEvent
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.key.KeyType
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.probability.ChanceFormatter
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.KeyGivePage
import so.alaz.slate.storage.KeyGiveRecord
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.ReceiptFilter
import so.alaz.slate.storage.ReceiptPage
import so.alaz.slate.storage.ReceiptStep
import so.alaz.slate.storage.RecoveredClaim
import so.alaz.slate.storage.StorageService
import so.alaz.taffy.platform.CommandHelpers

/**
 * `/slate audit [query]`: lists the receipts of openings a page at a time, filtered as [AuditQuery] reads the query,
 * or shows one receipt in full. A query that names a player and no state also lists that player's key gives, the same
 * page of them, matching the crate and times of the query. Receipt ids in the output run `/slate audit <id>` when
 * clicked, and the page links run the same query for the page before or after it.
 */
object AuditCommand {
    private const val COMMAND = "/slate audit"

    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("audit")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_AUDIT))
            .executes { context -> run(context.source.sender, null) }
            .then(
                Commands.argument("query", StringArgumentType.greedyString())
                    .suggests { _, builder -> CommandCandidates.suggestFlags(builder, AuditQuery.OPTIONS) }
                    .executes { context -> run(context.source.sender, StringArgumentType.getString(context, "query")) },
            )
            .build()

    private fun run(sender: CommandSender, raw: String?): Int {
        val storage = SlateAPI.storageService()
        val scope = SlateAPI.pluginScope()
        val messages = SlateAPI.messages()
        if (storage == null || scope == null || messages == null) {
            CommandMessages.notInitialized(sender)
            return 0
        }
        val now = Instant.now()
        return when (val query = AuditQuery.parse(raw, now, ZONE)) {
            is AuditQuery.Invalid -> {
                CommandMessages.chat(sender, query.key, query.placeholders)
                0
            }
            is AuditQuery.Show -> {
                CommandMessages.chat(sender, MessageKeys.AUDIT_LOADING)
                scope.launch { reporting(sender) { show(sender, storage, messages, query.id) } }
                Command.SINGLE_SUCCESS
            }
            is AuditQuery.Listing -> {
                val filter = receiptFilter(query.filter)
                CommandMessages.chat(sender, MessageKeys.AUDIT_LOADING)
                scope.launch { reporting(sender) { list(sender, storage, messages, query, filter, now) } }
                Command.SINGLE_SUCCESS
            }
        }
    }

    /**
     * The [ReceiptFilter] of [filter]. Its player is the UUID it names, or that of the online or cached player of that
     * name, and otherwise the name itself. Reads the server's player lists, so call on a thread that may.
     */
    private fun receiptFilter(filter: AuditFilter): ReceiptFilter {
        val player = filter.player
        val uuid = player?.let { text ->
            if (UUID_TEXT.matches(text)) {
                UUID.fromString(text)
            } else {
                Bukkit.getPlayerExact(text)?.uniqueId ?: Bukkit.getOfflinePlayerIfCached(text)?.uniqueId
            }
        }
        return ReceiptFilter(
            uuid = uuid,
            playerName = player.takeIf { uuid == null },
            crateId = filter.crateId,
            states = filter.states,
            createdFrom = filter.since,
            createdBefore = filter.until,
        )
    }

    /** Runs [work], and tells [sender] when it fails. */
    private suspend fun reporting(sender: CommandSender, work: suspend () -> Unit) {
        try {
            work()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            CommandMessages.dispatchForSender(sender) {
                CommandMessages.chat(sender, MessageKeys.AUDIT_FAILED, mapOf("error" to (failure.message ?: failure.javaClass.simpleName)))
            }
        }
    }

    /**
     * Lists page [AuditQuery.Listing.page] of the receipts [filter] matches. When [AuditFilter.listsEveryReceipt], page 1 then
     * lists up to [AuditQuery.Listing.checkLimit] of each kind of opening and claim staff check by hand: the openings in
     * [OpenOperationState.UNKNOWN], those whose delivery ended with a step in [DeliveryStepStatus.ATTEMPTED], the
     * unfinished openings that name no server, which startup recovery never ends, the openings of any server left
     * unfinished for longer than [STALE_AFTER], the parts of pending prizes whose claim stopped while giving them, the
     * pending prizes a claim of any server has held for longer than [STALE_AFTER], and the queued physical key gives a
     * delivery of any server has held for longer than [STALE_AFTER].
     *
     * The page links ask for receipts opened before [now] when [query] sets no end, so later openings do not move the
     * rows from one page to the next.
     */
    private suspend fun list(
        sender: CommandSender,
        storage: StorageService,
        messages: SlateMessages,
        query: AuditQuery.Listing,
        filter: ReceiptFilter,
        now: Instant,
    ) {
        val offset = ((query.page - 1).toLong() * query.pageSize).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val page = storage.listReceipts(filter, offset, query.pageSize)
        val gives = if (query.filter.listsKeyGives) storage.listKeyGives(filter, offset, query.pageSize) else null
        val checks = if (query.filter.listsEveryReceipt && query.page == 1) {
            val staleBefore = now.minus(STALE_AFTER)
            Checks(
                storage.listUnknownOpenOperations(query.checkLimit, staleBefore),
                storage.listUnknownClaims(query.checkLimit, staleBefore),
                storage.listHeldKeyGives(query.checkLimit, staleBefore),
            )
        } else {
            null
        }
        val linked = if (query.filter.until == null) query.copy(filter = query.filter.copy(until = now)) else query
        CommandMessages.dispatchForSender(sender) {
            sendPage(sender, messages, query, linked, page, gives)
            checks?.let { listChecks(sender, messages, it) }
        }
    }

    /** The openings, claims and key gives staff check by hand. */
    private class Checks(
        val operations: List<OpenOperation>,
        val claims: List<RecoveredClaim>,
        val keyGives: List<QueuedKeyGive>,
    )

    /**
     * Sends [page] of [query] and, when not null, the key gives [gives] of the same page, with links to the pages of
     * [linked] before and after it. The page count is that of whichever of the two has more. Call on the sender's
     * thread.
     */
    private fun sendPage(
        sender: CommandSender,
        messages: SlateMessages,
        query: AuditQuery.Listing,
        linked: AuditQuery.Listing,
        page: ReceiptPage,
        gives: KeyGivePage?,
    ) {
        val pages = maxOf(pageCount(page.total, query.pageSize), pageCount(gives?.total ?: 0, query.pageSize))
        val first = (query.page - 1).toLong() * query.pageSize + 1
        if (page.total == 0) {
            CommandMessages.chat(sender, MessageKeys.AUDIT_LIST_EMPTY)
        } else if (page.receipts.isNotEmpty()) {
            CommandMessages.chat(
                sender,
                MessageKeys.AUDIT_LIST_HEADER,
                mapOf(
                    "first" to first,
                    "last" to first + page.receipts.size - 1,
                    "total" to page.total,
                    "keys" to page.keysKept,
                    "unknown" to page.keysUnknown,
                ),
            )
            page.receipts.forEach { sendRow(sender, messages, it) }
        }
        if (gives != null) {
            if (gives.total == 0) {
                CommandMessages.chat(sender, MessageKeys.AUDIT_GIVES_EMPTY)
            } else if (gives.gives.isNotEmpty()) {
                CommandMessages.chat(
                    sender,
                    MessageKeys.AUDIT_GIVES_HEADER,
                    mapOf("first" to first, "last" to first + gives.gives.size - 1, "total" to gives.total),
                )
                gives.gives.forEach { sendGiveRow(sender, messages, it) }
            }
        }
        val shown = page.receipts.isNotEmpty() || gives?.gives?.isNotEmpty() == true
        if (!shown && pages > 0) {
            CommandMessages.chat(sender, MessageKeys.AUDIT_PAGE_PAST_END, mapOf("page" to query.page, "pages" to pages))
            return
        }
        if (pages > 1) {
            CommandMessages.chat(
                sender,
                MessageKeys.AUDIT_LIST_FOOTER,
                mapOf(
                    "page" to query.page,
                    "pages" to pages,
                    "previous" to pageLink(messages, MessageKeys.AUDIT_PREVIOUS_PAGE, linked, query.page - 1, pages),
                    "next" to pageLink(messages, MessageKeys.AUDIT_NEXT_PAGE, linked, query.page + 1, pages),
                ),
            )
        }
    }

    /** How many pages of [size] rows [total] rows take. */
    private fun pageCount(total: Int, size: Int): Int = if (total == 0) 0 else (total - 1) / size + 1

    /** The link under [key] that runs page [page] of [query], or nothing when [page] is not one of [pages]. */
    private fun pageLink(messages: SlateMessages, key: String, query: AuditQuery.Listing, page: Int, pages: Int): Component {
        if (page < 1 || page > pages) return Component.empty()
        val command = "$COMMAND ${AuditQuery.command(query, page)}".trimEnd()
        return messages.render(key).clickEvent(ClickEvent.runCommand(command))
    }

    private fun sendRow(sender: CommandSender, messages: SlateMessages, op: OpenOperation) {
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_LIST_ROW,
            mapOf(
                "time" to ROW_TIME.format(op.createdAt),
                "operationId" to receiptLink(messages, op.operationId, op.operationId.take(SHORT_ID)),
                "player" to (op.playerName ?: op.uuid.toString()),
                "crate" to op.crateId,
                "keys" to (op.keysDebited?.toString() ?: "?"),
                "state" to op.state,
                "prize" to (op.prizeId ?: "-"),
            ),
        )
    }

    private fun sendGiveRow(sender: CommandSender, messages: SlateMessages, give: KeyGiveRecord) {
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_GIVE_ROW,
            mapOf(
                "time" to ROW_TIME.format(give.createdAt),
                "player" to (give.playerName ?: give.uuid.toString()),
                "amount" to give.amount,
                "keyType" to if (give.keyType == KeyType.Physical) "physical" else "virtual",
                "crate" to give.crateId,
                "source" to give.source.serialized,
                "transaction" to (give.transactionId?.let { copyable(messages, it) } ?: Component.text("-")),
                "server" to (give.serverId ?: "-"),
                "outcome" to outcome(messages, give),
            ),
        )
    }

    /** Where the keys of [give] went, each place as its message, separated by commas. */
    private fun outcome(messages: SlateMessages, give: KeyGiveRecord): Component {
        val parts = listOfNotNull(
            give.placed.takeIf { it > 0 }?.let { messages.render(MessageKeys.AUDIT_GIVE_PLACED, mapOf("amount" to it)) },
            give.dropped.takeIf { it > 0 }?.let {
                messages.render(
                    MessageKeys.AUDIT_GIVE_DROPPED,
                    mapOf("amount" to it, "location" to (give.droppedAt?.toString() ?: "-")),
                )
            },
            give.virtual.takeIf { it > 0 }?.let { messages.render(MessageKeys.AUDIT_GIVE_VIRTUAL, mapOf("amount" to it)) },
            give.queued.takeIf { it > 0 }?.let { messages.render(MessageKeys.AUDIT_GIVE_QUEUED, mapOf("amount" to it)) },
        )
        if (parts.isEmpty()) return messages.render(MessageKeys.AUDIT_GIVE_NOTHING)
        val outcome = Component.text()
        parts.forEachIndexed { index, part ->
            if (index > 0) outcome.append(Component.text(", "))
            outcome.append(part)
        }
        return outcome.build()
    }

    /** [shown], which runs `/slate audit <operationId>` when clicked. */
    private fun receiptLink(messages: SlateMessages, operationId: String, shown: String): Component =
        Component.text(shown)
            .clickEvent(ClickEvent.runCommand("$COMMAND $operationId"))
            .hoverEvent(HoverEvent.showText(messages.render(MessageKeys.AUDIT_SHOW_HOVER, mapOf("operationId" to operationId))))

    /** [text], which copies itself when clicked. */
    private fun copyable(messages: SlateMessages, text: String): Component =
        Component.text(text)
            .clickEvent(ClickEvent.copyToClipboard(text))
            .hoverEvent(HoverEvent.showText(messages.render(MessageKeys.AUDIT_COPY_HOVER)))

    /**
     * Shows the receipt whose id is [id], or lists the newest [AMBIGUOUS_LIMIT] receipts whose id starts with [id] when
     * no id is [id] and several start with it.
     */
    private suspend fun show(sender: CommandSender, storage: StorageService, messages: SlateMessages, id: String) {
        val found = storage.findReceipts(id, AMBIGUOUS_LIMIT + 1)
        val receipt = found.singleOrNull()
        val steps = receipt?.let { storage.listReceiptSteps(it.operationId, HISTORY_LIMIT + 1) }.orEmpty()
        CommandMessages.dispatchForSender(sender) {
            when {
                found.isEmpty() -> CommandMessages.chat(sender, MessageKeys.AUDIT_NOT_FOUND, mapOf("id" to id))
                receipt == null -> {
                    val key = if (found.size > AMBIGUOUS_LIMIT) MessageKeys.AUDIT_AMBIGUOUS_MORE else MessageKeys.AUDIT_AMBIGUOUS
                    CommandMessages.chat(sender, key, mapOf("id" to id, "count" to found.size.coerceAtMost(AMBIGUOUS_LIMIT)))
                    found.take(AMBIGUOUS_LIMIT).forEach { sendRow(sender, messages, it) }
                }
                else -> sendReceipt(sender, messages, receipt, steps)
            }
        }
    }

    /** Sends every field of [op] and its history [steps]. Call on the sender's thread. */
    private fun sendReceipt(sender: CommandSender, messages: SlateMessages, op: OpenOperation, steps: List<ReceiptStep>) {
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_HEADER,
            mapOf("operationId" to copyable(messages, op.operationId), "state" to op.state),
        )
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_PLAYER,
            mapOf(
                "player" to (op.playerName ?: "-"),
                "uuid" to copyable(messages, op.uuid.toString()),
                "crate" to op.crateId,
                "keyType" to if (op.keyType == KeyType.Physical) "physical" else "virtual",
                "server" to (op.serverId ?: "-"),
            ),
        )
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_TIMES,
            mapOf("created" to DETAIL_TIME.format(op.createdAt), "updated" to DETAIL_TIME.format(op.updatedAt)),
        )
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_COST,
            mapOf(
                "keys" to (op.keysDebited?.toString() ?: "-"),
                "charged" to (op.amountCharged?.let(::money) ?: "-"),
                "pityBefore" to (op.pityBefore?.toString() ?: "-"),
                "pityAfter" to (op.pityAfter?.toString() ?: "-"),
                "limits" to op.limitReservations.joinToString(", ") { "${it.limit} ${it.used}/${it.max}" }.ifEmpty { "-" },
            ),
        )
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_ROLL,
            mapOf(
                "prize" to (op.prizeId ?: "-"),
                "chance" to (op.effectiveChance?.let { ChanceFormatter.percent(it) } ?: "-"),
                "roll" to (op.rollValue?.toString() ?: "-"),
                "seed" to (op.rollSeed?.toString() ?: "-"),
                "selector" to (op.selectorVersion?.toString() ?: "-"),
            ),
        )
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_DETAIL_HASH,
            mapOf("hash" to (op.contentHash?.let { copyable(messages, it) } ?: Component.text("-"))),
        )
        op.errorMessage?.let { CommandMessages.chat(sender, MessageKeys.AUDIT_DETAIL_ERROR, mapOf("error" to it)) }
        if (op.deliverySteps.isEmpty()) {
            CommandMessages.chat(sender, MessageKeys.AUDIT_DETAIL_STEPS_EMPTY)
        } else {
            CommandMessages.chat(sender, MessageKeys.AUDIT_DETAIL_STEPS_HEADER, mapOf("count" to op.deliverySteps.size))
            op.deliverySteps.forEachIndexed { index, step ->
                CommandMessages.chat(
                    sender,
                    MessageKeys.AUDIT_DETAIL_STEP,
                    mapOf("index" to index + 1, "type" to step.type, "status" to step.status, "detail" to (step.detail ?: "")),
                )
            }
        }
        CommandMessages.chat(sender, MessageKeys.AUDIT_DETAIL_HISTORY_HEADER, mapOf("count" to steps.size.coerceAtMost(HISTORY_LIMIT)))
        steps.take(HISTORY_LIMIT).forEach { step ->
            CommandMessages.chat(
                sender,
                MessageKeys.AUDIT_DETAIL_HISTORY_ROW,
                mapOf("time" to DETAIL_TIME.format(step.createdAt), "state" to step.state, "message" to (step.message ?: "")),
            )
        }
        if (steps.size > HISTORY_LIMIT) CommandMessages.chat(sender, MessageKeys.AUDIT_DETAIL_HISTORY_MORE)
    }

    /**
     * Lists the openings, the claims and the queued key gives of [checks] that staff check by hand. Call on the
     * sender's thread.
     */
    private fun listChecks(sender: CommandSender, messages: SlateMessages, checks: Checks) {
        val operations = checks.operations
        val claims = checks.claims
        val keyGives = checks.keyGives
        if (operations.isEmpty() && claims.isEmpty() && keyGives.isEmpty()) {
            CommandMessages.chat(sender, MessageKeys.AUDIT_UNKNOWN_EMPTY)
            return
        }
        CommandMessages.chat(
            sender,
            MessageKeys.AUDIT_UNKNOWN_HEADER,
            mapOf("count" to operations.size + claims.size + keyGives.size),
        )
        operations.forEach { op ->
            val unknownSteps = op.deliverySteps
                .filter { it.status == DeliveryStepStatus.ATTEMPTED }
                .joinToString(", ") { listOfNotNull(it.type, it.detail).joinToString(" ") }
            CommandMessages.chat(
                sender,
                MessageKeys.AUDIT_UNKNOWN_ROW,
                mapOf(
                    "operationId" to receiptLink(messages, op.operationId, op.operationId),
                    "player" to (op.playerName ?: op.uuid.toString()),
                    "crate" to op.crateId,
                    "server" to (op.serverId ?: "-"),
                    "state" to op.state,
                    "steps" to unknownSteps.ifEmpty { "-" },
                    "error" to (op.errorMessage ?: "-"),
                ),
            )
        }
        claims.forEach { claim ->
            val placeholders = mapOf(
                "prize" to claim.prize.prizeId,
                "crate" to claim.prize.crateId,
                "player" to claim.uuid.toString(),
                "operationId" to (claim.prize.operationId?.let { receiptLink(messages, it, it) } ?: Component.text("-")),
            )
            if (claim.unknown) {
                CommandMessages.chat(sender, MessageKeys.AUDIT_UNKNOWN_CLAIM_ROW, placeholders)
            } else {
                CommandMessages.chat(
                    sender,
                    MessageKeys.AUDIT_HELD_CLAIM_ROW,
                    placeholders + ("server" to (claim.heldBy ?: "-")),
                )
            }
        }
        keyGives.forEach { give ->
            CommandMessages.chat(
                sender,
                MessageKeys.AUDIT_HELD_KEY_GIVE_ROW,
                mapOf(
                    "amount" to give.amount,
                    "crate" to give.crateId,
                    "player" to give.playerName,
                    "uuid" to give.uuid.toString(),
                    "transaction" to (give.transactionId ?: "-"),
                    "server" to (give.heldBy ?: "-"),
                ),
            )
        }
    }

    private fun money(amount: BigDecimal): String = amount.stripTrailingZeros().toPlainString()

    /** How long an opening, claim or queued key give delivery stays unfinished before it is listed for staff. */
    private val STALE_AFTER: Duration = Duration.ofHours(1)

    /** The zone of the server, in which times are read and shown. */
    private val ZONE: ZoneId = ZoneId.systemDefault()

    private val ROW_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZONE)

    private val DETAIL_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss z").withZone(ZONE)

    private val UUID_TEXT = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /** The characters of a receipt id a page row shows. */
    private const val SHORT_ID = 8

    /** How many receipts whose id starts with the id asked for are listed. */
    private const val AMBIGUOUS_LIMIT = 10

    /** How many rows of a receipt's history are shown. */
    private const val HISTORY_LIMIT = 30
}
