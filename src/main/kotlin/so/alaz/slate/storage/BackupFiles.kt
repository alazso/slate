package so.alaz.slate.storage

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * The files of a backups folder that [TaffyStorage.restore] accepts, each a file of the folder itself named as one of:
 *
 * - `manual-<label>-<UTC yyyyMMdd-HHmmss>.db`, a copy taken with [TaffyStorage.backup];
 * - `data-<version>-<UTC yyyyMMdd-HHmmss>.db`, a copy Taffy's storage takes before a schema update;
 * - `slate-<seconds>.db.bak`, a copy `/slate backup` of Slate 0.6.0 took.
 */
object BackupFiles {
    /** Why [choose] refused a name. */
    enum class Refusal {
        /** The name is a path, such as one with `/`, `\` or `..`, or leads out of the folder through a link. */
        OUTSIDE_BACKUPS,

        /** The name is not one of the accepted names, or names something other than a file. */
        NOT_A_BACKUP,

        /** No file of the name is in the folder. */
        MISSING,

        /** The file does not start with the header of a SQLite database. */
        NOT_SQLITE,
    }

    /** What [choose] found for a name. */
    sealed interface Choice {
        /** The backup [file], in the folder. */
        data class Accepted(val file: Path) : Choice

        /** The name was refused for [reason]. */
        data class Refused(val reason: Refusal) : Choice
    }

    /**
     * The backup named [name] in [folder]. A name with `/` or `\`, and the names `.` and `..`, are refused as outside
     * the folder before the folder is read, and so is a file whose real path, with links followed, is not in the real
     * path of [folder].
     */
    fun choose(folder: Path, name: String): Choice {
        if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            return Choice.Refused(Refusal.OUTSIDE_BACKUPS)
        }
        if (!accepts(name)) return Choice.Refused(Refusal.NOT_A_BACKUP)
        val file = folder.resolve(name)
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Choice.Refused(Refusal.MISSING)
        val inFolder = try {
            file.toRealPath().parent == folder.toRealPath()
        } catch (missing: IOException) {
            return Choice.Refused(Refusal.MISSING)
        }
        if (!inFolder) return Choice.Refused(Refusal.OUTSIDE_BACKUPS)
        if (!file.isRegularFile()) return Choice.Refused(Refusal.NOT_A_BACKUP)
        if (!isSqlite(file)) return Choice.Refused(Refusal.NOT_SQLITE)
        return Choice.Accepted(file)
    }

    /**
     * The names of the files in [folder] that are named as [choose] accepts, newest first by modification time. It
     * is empty when [folder] does not exist or cannot be read.
     */
    fun names(folder: Path): List<String> = try {
        Files.list(folder).use { files ->
            files.filter { accepts(it.name) && it.isRegularFile() }
                .toList()
                .sortedByDescending { it.getLastModifiedTime() }
                .map { it.name }
        }
    } catch (unreadable: IOException) {
        emptyList()
    }

    /** Whether [name] is one of the names [choose] accepts. */
    fun accepts(name: String): Boolean = ACCEPTED.any { it.matches(name) }

    private fun isSqlite(file: Path): Boolean = try {
        Files.newInputStream(file).use { it.readNBytes(SQLITE_HEADER.size) }.contentEquals(SQLITE_HEADER)
    } catch (unreadable: IOException) {
        false
    }

    private val ACCEPTED = listOf(
        Regex("""manual-[A-Za-z0-9._-]{1,64}-\d{8}-\d{6}\.db"""),
        Regex("""data-[A-Za-z0-9._-]+-\d{8}-\d{6}\.db"""),
        Regex("""slate-\d+\.db\.bak"""),
    )

    /** The first 16 bytes of every SQLite database file. */
    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)
}
