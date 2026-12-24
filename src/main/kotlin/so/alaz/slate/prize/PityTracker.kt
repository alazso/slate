package so.alaz.slate.prize

import java.util.UUID
import so.alaz.slate.storage.StorageService

interface PityTracker {
    suspend fun current(uuid: UUID, crateId: String): Int
    suspend fun increment(uuid: UUID, crateId: String): Int
    suspend fun reset(uuid: UUID, crateId: String)
}

class StorageBackedPityTracker(
    private val storageService: StorageService,
) : PityTracker {
    override suspend fun current(uuid: UUID, crateId: String): Int =
        storageService.getPityCount(uuid, crateId)

    override suspend fun increment(uuid: UUID, crateId: String): Int =
        storageService.incrementPityCount(uuid, crateId)

    override suspend fun reset(uuid: UUID, crateId: String) {
        storageService.setPityCount(uuid, crateId, 0)
    }
}
