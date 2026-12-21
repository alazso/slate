package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * The server this process runs as. [serverId] stays the same across restarts, and [runId] is new at each start. Each
 * receipt and each claim of pending prizes records the [serverId] of the server that wrote it, and startup recovery
 * ends only those of its own server, so servers that share one database never end each other's work.
 *
 * @throws IllegalArgumentException when [serverId] is not 1 to [MAX_LENGTH] letters, digits, `-`, `_` or `.`
 */
class ServerIdentity(val serverId: String, val runId: String = UUID.randomUUID().toString()) {
    init {
        require(VALID.matches(serverId)) { "A server id is 1 to $MAX_LENGTH letters, digits, '-', '_' or '.', not '$serverId'" }
    }

    /** The start of the id of each claim of this run: `<serverId>:<runId>:`. */
    val claimPrefix: String = "$serverId:$runId:"

    /** A new claim id of this run, which starts with [claimPrefix]. */
    fun newClaimId(): String = claimPrefix + UUID.randomUUID()

    override fun toString(): String = "ServerIdentity($serverId, run $runId)"

    companion object {
        /** The file of the plugin data folder that holds the server id. */
        const val FILE_NAME = "server-id.txt"

        /** The longest server id, which fits the `server_id` and `claim_server` columns. */
        const val MAX_LENGTH = 36

        private val VALID = Regex("[A-Za-z0-9._-]{1,$MAX_LENGTH}")

        /** The byte order mark some editors write at the start of a UTF-8 file. */
        private const val BYTE_ORDER_MARK = "\uFEFF"

        /**
         * The identity whose server id is the first line of [FILE_NAME] in [folder], without a leading byte order mark
         * and surrounding whitespace. When the file does not exist, or its first line is not a valid server id, a new
         * random UUID is written to it first, and [replaced] is called with the line it replaced, or null when there
         * was no file.
         *
         * @throws java.io.IOException when the file cannot be read or written
         */
        fun load(folder: Path, replaced: (String?) -> Unit = {}): ServerIdentity {
            val file = folder.resolve(FILE_NAME)
            val stored = if (Files.exists(file)) {
                Files.readAllLines(file).firstOrNull()?.removePrefix(BYTE_ORDER_MARK)?.trim().orEmpty()
            } else {
                null
            }
            if (stored != null && VALID.matches(stored)) return ServerIdentity(stored)
            val created = UUID.randomUUID().toString()
            Files.createDirectories(folder)
            val staged = folder.resolve("$FILE_NAME.tmp")
            Files.writeString(staged, created + System.lineSeparator())
            Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            replaced(stored)
            return ServerIdentity(created)
        }
    }
}
