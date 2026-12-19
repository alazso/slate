package so.alaz.slate.storage

import java.util.UUID
import so.alaz.slate.key.KeyType

/** The first write of a receipt in [state], for storage tests. */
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
) = OpenOperationCreate(
    operationId = operationId,
    requestId = requestId,
    uuid = uuid,
    playerName = "Alex",
    crateId = crateId,
    keyType = keyType,
    contentHash = "a".repeat(64),
    selectorVersion = 1,
    keysDebited = keysDebited,
    limitReservations = limitReservations,
    state = state,
    step = "key consumed",
    errorMessage = errorMessage,
)
