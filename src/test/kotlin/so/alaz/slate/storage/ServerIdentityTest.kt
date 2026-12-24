package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class ServerIdentityTest {
    @TempDir
    lateinit var folder: Path

    @Test
    fun `the first load writes a new UUID and later loads read it back with a new run id`() {
        val replaced = mutableListOf<String?>()

        val first = ServerIdentity.load(folder) { replaced += it }
        val second = ServerIdentity.load(folder) { replaced += it }

        assertEquals(first.serverId, UUID.fromString(first.serverId).toString())
        assertEquals(first.serverId, Files.readAllLines(folder.resolve(ServerIdentity.FILE_NAME)).first())
        assertEquals(first.serverId, second.serverId)
        assertNotEquals(first.runId, second.runId)
        assertEquals(listOf<String?>(null), replaced)
    }

    @Test
    fun `a server id set by the owner is kept, and an invalid one is replaced`() {
        Files.writeString(folder.resolve(ServerIdentity.FILE_NAME), "  lobby-1  \nignored\n")
        assertEquals("lobby-1", ServerIdentity.load(folder).serverId)

        Files.writeString(folder.resolve(ServerIdentity.FILE_NAME), "two words")
        val replaced = mutableListOf<String?>()
        val identity = ServerIdentity.load(folder) { replaced += it }

        assertEquals(listOf<String?>("two words"), replaced)
        assertEquals(identity.serverId, Files.readAllLines(folder.resolve(ServerIdentity.FILE_NAME)).first())
        assertEquals(identity.serverId, UUID.fromString(identity.serverId).toString())
    }

    @Test
    fun `a server id saved with a byte order mark is kept`() {
        Files.writeString(folder.resolve(ServerIdentity.FILE_NAME), "\uFEFFlobby-1\n")
        val replaced = mutableListOf<String?>()

        val identity = ServerIdentity.load(folder) { replaced += it }

        assertEquals("lobby-1", identity.serverId)
        assertEquals(emptyList<String?>(), replaced)
    }

    @Test
    fun `each claim id names the server and the run and fits the claim_id column`() {
        val identity = ServerIdentity(UUID.randomUUID().toString())

        val claimId = identity.newClaimId()

        assertTrue(claimId.startsWith("${identity.serverId}:${identity.runId}:"))
        assertNotEquals(claimId, identity.newClaimId())
        assertTrue(claimId.length <= CLAIM_ID_COLUMN, claimId)
        assertThrows<IllegalArgumentException> { ServerIdentity("a:b") }
        assertThrows<IllegalArgumentException> { ServerIdentity("x".repeat(ServerIdentity.MAX_LENGTH + 1)) }
    }

    private companion object {
        /** The length of `pending_prizes.claim_id` on MySQL, MariaDB and PostgreSQL. */
        const val CLAIM_ID_COLUMN = 128
    }
}
