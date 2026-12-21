package so.alaz.slate.command.sub

import com.mojang.brigadier.Command
import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.tree.LiteralCommandNode
import java.time.Duration
import java.time.Instant
import io.papermc.paper.command.brigadier.CommandSourceStack
import io.papermc.paper.command.brigadier.Commands
import kotlinx.coroutines.launch
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.OpenOperation
import so.alaz.slate.storage.OpenOperationState
import so.alaz.slate.storage.QueuedKeyGive
import so.alaz.slate.storage.RecoveredClaim
import so.alaz.taffy.platform.CommandHelpers

object AuditCommand {
    fun node(): LiteralCommandNode<CommandSourceStack> =
        Commands.literal("audit")
            .requires(CommandHelpers.permission(SlatePermissions.ADMIN_AUDIT))
            .executes { context ->
                listRecent(context.source, 20)
            }
            .then(
                Commands.argument("limit", IntegerArgumentType.integer(1, 100))
                    .executes { context ->
                        listRecent(context.source, IntegerArgumentType.getInteger(context, "limit"))
                    },
            )
            .build()

    /**
     * Lists the [limit] most recent openings, then up to [limit] openings and claims staff check by hand: the openings
     * in [OpenOperationState.UNKNOWN], those whose delivery ended with a step in [DeliveryStepStatus.ATTEMPTED], the
     * unfinished openings that name no server, which startup recovery never ends, the openings of any server left
     * unfinished for longer than [STALE_AFTER], the parts of pending prizes whose claim stopped while giving them, and
     * the pending prizes a claim of any server has held for longer than [STALE_AFTER], and the queued physical key gives
     * a delivery of any server has held for longer than [STALE_AFTER].
     */
    private fun listRecent(source: CommandSourceStack, limit: Int): Int {
        val storage = SlateAPI.storageService()
        val scope = SlateAPI.pluginScope()
        if (storage == null || scope == null) {
            CommandMessages.notInitialized(source.sender)
            return 0
        }
        CommandMessages.chat(source.sender, MessageKeys.AUDIT_LOADING)
        scope.launch {
            val rows = storage.listRecentOpenOperations(limit)
            val staleBefore = Instant.now().minus(STALE_AFTER)
            val unknown = storage.listUnknownOpenOperations(limit, staleBefore)
            val claims = storage.listUnknownClaims(limit, staleBefore)
            val keyGives = storage.listHeldKeyGives(limit, staleBefore)
            CommandMessages.dispatchForSender(source.sender) {
                if (rows.isEmpty()) {
                    CommandMessages.chat(source.sender, MessageKeys.AUDIT_EMPTY)
                } else {
                    CommandMessages.chat(source.sender, MessageKeys.AUDIT_HEADER, mapOf("count" to rows.size))
                    rows.take(limit).forEach { op ->
                        CommandMessages.chat(
                            source.sender,
                            MessageKeys.AUDIT_ROW,
                            mapOf(
                                "operationId" to op.operationId.take(8),
                                "crate" to op.crateId,
                                "state" to op.state,
                                "prize" to (op.prizeId ?: "-"),
                                "error" to (op.errorMessage ?: "-"),
                            ),
                        )
                    }
                }
                listUnknown(source, unknown, claims, keyGives)
            }
        }
        return Command.SINGLE_SUCCESS
    }

    /**
     * Lists the openings [operations], the claims [claims] and the queued key gives [keyGives] that staff check by hand.
     * Call on the sender's thread.
     */
    private fun listUnknown(
        source: CommandSourceStack,
        operations: List<OpenOperation>,
        claims: List<RecoveredClaim>,
        keyGives: List<QueuedKeyGive>,
    ) {
        if (operations.isEmpty() && claims.isEmpty() && keyGives.isEmpty()) {
            CommandMessages.chat(source.sender, MessageKeys.AUDIT_UNKNOWN_EMPTY)
            return
        }
        CommandMessages.chat(
            source.sender,
            MessageKeys.AUDIT_UNKNOWN_HEADER,
            mapOf("count" to operations.size + claims.size + keyGives.size),
        )
        operations.forEach { op ->
            val unknownSteps = op.deliverySteps
                .filter { it.status == DeliveryStepStatus.ATTEMPTED }
                .joinToString(", ") { listOfNotNull(it.type, it.detail).joinToString(" ") }
            CommandMessages.chat(
                source.sender,
                MessageKeys.AUDIT_UNKNOWN_ROW,
                mapOf(
                    "operationId" to op.operationId,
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
                "operationId" to (claim.prize.operationId ?: "-"),
            )
            if (claim.unknown) {
                CommandMessages.chat(source.sender, MessageKeys.AUDIT_UNKNOWN_CLAIM_ROW, placeholders)
            } else {
                CommandMessages.chat(
                    source.sender,
                    MessageKeys.AUDIT_HELD_CLAIM_ROW,
                    placeholders + ("server" to (claim.heldBy ?: "-")),
                )
            }
        }
        keyGives.forEach { give ->
            CommandMessages.chat(
                source.sender,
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

    /** How long an opening, claim or queued key give delivery stays unfinished before it is listed for staff. */
    private val STALE_AFTER: Duration = Duration.ofHours(1)
}
