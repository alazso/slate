package so.alaz.slate.storage

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.storage.BackupFiles.Choice
import so.alaz.slate.storage.BackupFiles.Refusal

class BackupFilesTest {
    @TempDir
    lateinit var dataPath: Path

    private lateinit var backups: Path

    @BeforeEach
    fun createFolders() {
        backups = Files.createDirectories(dataPath.resolve("backups"))
    }

    @Test
    fun `a manual, data and 0_6_0 backup in the folder are accepted`() {
        listOf("manual-admin-20261215-101500.db", "data-0.7.0-20261215-101500.db", "slate-1765793700.db.bak")
            .forEach { name ->
                val file = sqliteFile(name)

                assertEquals(Choice.Accepted(file), BackupFiles.choose(backups, name), name)
            }
    }

    @Test
    fun `a path that leads out of the folder is refused before the folder is read`() {
        Files.writeString(dataPath.resolve(SQLITE_FILE), SQLITE_HEADER)
        listOf(
            "../slate.db",
            "../backups/manual-admin-20261215-101500.db",
            "..\\slate.db",
            "sub/../../slate.db",
            "..",
            ".",
            dataPath.resolve(SQLITE_FILE).toAbsolutePath().toString(),
            "/etc/passwd",
        ).forEach { name ->
            assertEquals(Choice.Refused(Refusal.OUTSIDE_BACKUPS), BackupFiles.choose(backups, name), name)
        }
    }

    @Test
    fun `a name a backup does not have is refused`() {
        listOf(
            "slate.db",
            "manual-admin-20261215-101500.db.tmp",
            "manual--20261215-101500.db",
            "data-0.7.0-2026-101500.db",
            "slate-.db.bak",
            "notes.txt",
            "manual-admin-20261215-101500.db ",
        ).forEach { name ->
            sqliteFile(name.trim())

            assertEquals(Choice.Refused(Refusal.NOT_A_BACKUP), BackupFiles.choose(backups, name), name)
        }
    }

    @Test
    fun `a folder named as a backup is refused`() {
        Files.createDirectory(backups.resolve("manual-admin-20261215-101500.db"))

        assertEquals(
            Choice.Refused(Refusal.NOT_A_BACKUP),
            BackupFiles.choose(backups, "manual-admin-20261215-101500.db"),
        )
    }

    @Test
    fun `a backup that is not in the folder is missing`() {
        assertEquals(
            Choice.Refused(Refusal.MISSING),
            BackupFiles.choose(backups, "manual-admin-20261215-101500.db"),
        )
    }

    @Test
    fun `a file that is not a SQLite database is refused`() {
        Files.writeString(backups.resolve("slate-1765793700.db.bak"), "not a database")
        Files.write(backups.resolve("manual-admin-20261215-101500.db"), ByteArray(0))

        assertEquals(Choice.Refused(Refusal.NOT_SQLITE), BackupFiles.choose(backups, "slate-1765793700.db.bak"))
        assertEquals(Choice.Refused(Refusal.NOT_SQLITE), BackupFiles.choose(backups, "manual-admin-20261215-101500.db"))
    }

    @Test
    fun `a link in the folder to a database outside it is refused`() {
        val outside = dataPath.resolve(SQLITE_FILE)
        Files.writeString(outside, SQLITE_HEADER)
        val link = backups.resolve("manual-admin-20261215-101500.db")
        val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
        assumeTrue(linked, "this file system or account cannot create symbolic links")

        assertEquals(Choice.Refused(Refusal.OUTSIDE_BACKUPS), BackupFiles.choose(backups, link.fileName.toString()))
    }

    @Test
    fun `names lists the accepted files of the folder, newest first`() {
        val older = sqliteFile("slate-1765793700.db.bak")
        val newer = sqliteFile("manual-admin-20261215-101500.db")
        sqliteFile("manual-admin-20261215-101500.db.tmp")
        sqliteFile("notes.txt")
        Files.setLastModifiedTime(older, FileTime.from(Instant.parse("2026-12-01T00:00:00Z")))
        Files.setLastModifiedTime(newer, FileTime.from(Instant.parse("2026-12-15T10:15:00Z")))

        assertEquals(listOf(newer.fileName.toString(), older.fileName.toString()), BackupFiles.names(backups))
    }

    @Test
    fun `names of a folder that does not exist is empty`() {
        assertEquals(emptyList<String>(), BackupFiles.names(dataPath.resolve("missing")))
    }

    private fun sqliteFile(name: String): Path {
        val file = backups.resolve(name)
        Files.writeString(file, SQLITE_HEADER)
        return file
    }

    private companion object {
        const val SQLITE_HEADER = "SQLite format 3\u0000 and the rest of a database"
    }
}
