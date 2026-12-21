package so.alaz.slate.storage

import java.util.UUID
import so.alaz.slate.key.KeyType

/** The server id that [receiptCreate] writes receipts for unless a test names another. */
const val TEST_SERVER_ID = "server-a"

/** The first write of a receipt in [state] by the server [serverId] for the player [playerName], for storage tests. */
fun receiptCreate(
    operationId: String,
    requestId: String,
    uuid: UUID,
    crateId: String,
    keyType: KeyType = KeyType.Virtual,
    state: OpenOperationState = OpenOperationState.KEY_CONSUMED,
    keysDebited: Int = 1,
    errorMessage: String? = null,
    limitReservations: List<LimitReservation> = emptyList(),
    serverId: String? = TEST_SERVER_ID,
    playerName: String = "Alex",
) = OpenOperationCreate(
    operationId = operationId,
    requestId = requestId,
    uuid = uuid,
    playerName = playerName,
    crateId = crateId,
    keyType = keyType,
    contentHash = "a".repeat(64),
    selectorVersion = 1,
    keysDebited = keysDebited,
    limitReservations = limitReservations,
    state = state,
    step = "key consumed",
    errorMessage = errorMessage,
    serverId = serverId,
)
