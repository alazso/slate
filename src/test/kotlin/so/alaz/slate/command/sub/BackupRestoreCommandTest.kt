package so.alaz.slate.command.sub

import com.mojang.brigadier.CommandDispatcher
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import io.mockk.verifyOrder
import io.papermc.paper.command.brigadier.CommandSourceStack
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.bukkit.command.CommandSender
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import so.alaz.slate.SlatePlugin
import so.alaz.slate.api.SlateAPI
import so.alaz.slate.command.SlateCommands
import so.alaz.slate.command.SlatePermissions
import so.alaz.slate.message.MessageKeys
import so.alaz.slate.message.SlateMessages
import so.alaz.slate.storage.RestoreResult
import so.alaz.slate.storage.TaffyStorage
import so.alaz.taffy.storage.Dialect

class BackupRestoreCommandTest {
    @TempDir
    lateinit var dataPath: Path

    private val messages = mockk<SlateMessages>(relaxed = true)

    @AfterEach
    fun tearDown() {
        unmockkObject(SlateAPI)
    }

    @Test
    fun `backup and restore need their permissions`() {
        val root = SlateCommands.adminRoot()
        val backup = checkNotNull(root.getChild("backup"))
        val restore = checkNotNull(root.getChild("restore"))

        assertTrue(backup.requirement.test(sourceWith(SlatePermissions.ADMIN_BACKUP)))
        assertFalse(backup.requirement.test(sourceWith(SlatePermissions.ADMIN_RESTORE)))
        assertTrue(restore.requirement.test(sourceWith(SlatePermissions.ADMIN_RESTORE)))
        assertFalse(restore.requirement.test(sourceWith(SlatePermissions.ADMIN_BACKUP)))
    }

    @Test
    fun `slate backup on a PostgreSQL server names the database server's own tools and copies nothing`() {
        val storage = storage(Dialect.POSTGRES)

        val (result, sender) = run("slate backup", storage, SlatePermissions.ADMIN_BACKUP)

        assertEquals(0, result)
        verify { messages.send(sender, MessageKeys.BACKUP_SERVER_DATABASE, mapOf("database" to "PostgreSQL")) }
        coVerify(exactly = 0) { storage.backup(any()) }
    }

    @Test
    fun `slate backup on SQLite tells the sender the file of the copy`() {
        val storage = storage(Dialect.SQLITE)
        val copy = dataPath.resolve("backups/manual-admin-20261215-101500.db")
        coEvery { storage.backup("admin") } returns copy

        val (result, sender) = run("slate backup", storage, SlatePermissions.ADMIN_BACKUP)

        assertEquals(1, result)
        verify { messages.send(sender, MessageKeys.BACKUP_CREATED, mapOf("file" to copy.fileName)) }
    }

    @Test
    fun `slate restore on a PostgreSQL server names the database server's own tools`() {
        val storage = storage(Dialect.POSTGRES)

        val (result, sender) = run("slate restore slate-1765793700.db.bak", storage, SlatePermissions.ADMIN_RESTORE)

        assertEquals(0, result)
        verify { messages.send(sender, MessageKeys.RESTORE_SERVER_DATABASE, mapOf("database" to "PostgreSQL")) }
        coVerify(exactly = 0) { storage.restore(any(), any()) }
    }

    @Test
    fun `slate restore refuses a path that leads out of the backups folder and leaves the database alone`() {
        val storage = storage(Dialect.SQLITE)
        val database = dataPath.resolve("slate.db")
        Files.writeString(database, "the running database")

        listOf("../slate.db", "sub/../../slate.db", "..\\slate.db").forEach { name ->
            val (_, sender) = run("slate restore $name", storage, SlatePermissions.ADMIN_RESTORE)

            verify { messages.send(sender, MessageKeys.RESTORE_OUTSIDE_BACKUPS, mapOf("file" to name)) }
        }
        coVerify(exactly = 0) { storage.restore(any(), any()) }
        assertEquals("the running database", Files.readString(database))
    }

    @Test
    fun `slate restore tells the sender when it starts and the file the replaced database was saved as`() {
        val storage = storage(Dialect.SQLITE)
        val backup = Files.writeString(
            Files.createDirectories(dataPath.resolve("backups")).resolve("manual-admin-20261215-101500.db"),
            "SQLite format 3\u0000",
        )
        val previous = dataPath.resolve("backups/manual-pre-restore-20261215-102000.db")
        coEvery { storage.restore(backup, any()) } answers {
            secondArg<() -> Unit>().invoke()
            RestoreResult.Restored(previous)
        }

        val (result, sender) = run("slate restore ${backup.fileName}", storage, SlatePermissions.ADMIN_RESTORE)

        assertEquals(1, result)
        val file = backup.fileName.toString()
        verifyOrder {
            messages.send(sender, MessageKeys.RESTORE_STARTED, mapOf("file" to file))
            messages.send(sender, MessageKeys.RESTORE_RESTORED, mapOf("file" to file, "previous" to previous.fileName))
        }
    }

    @Test
    fun `slate restore while another restore runs tells the sender only that this one did not start`() {
        val storage = storage(Dialect.SQLITE)
        val backup = Files.writeString(
            Files.createDirectories(dataPath.resolve("backups")).resolve("manual-admin-20261215-101500.db"),
            "SQLite format 3\u0000",
        )
        coEvery { storage.restore(backup, any()) } returns RestoreResult.Busy

        val (_, sender) = run("slate restore ${backup.fileName}", storage, SlatePermissions.ADMIN_RESTORE)

        verify { messages.send(sender, MessageKeys.RESTORE_BUSY, emptyMap()) }
        verify(exactly = 0) { messages.send(sender, MessageKeys.RESTORE_STARTED, any()) }
    }

    private fun storage(dialect: Dialect): TaffyStorage {
        val storage = mockk<TaffyStorage>()
        every { storage.dialect } returns dialect
        every { storage.databaseName } returns if (dialect == Dialect.SQLITE) "SQLite" else "PostgreSQL"
        every { storage.backupFolder } returns dataPath.resolve("backups")
        return storage
    }

    /** Runs [command] as a sender with [permissions], with the coroutines of the command run on the calling thread. */
    private fun run(command: String, storage: TaffyStorage, vararg permissions: String): Pair<Int, CommandSender> {
        val plugin = mockk<SlatePlugin>()
        every { plugin.storageService } returns storage
        mockkObject(SlateAPI)
        every { SlateAPI.plugin() } returns plugin
        every { SlateAPI.messages() } returns messages
        every { SlateAPI.pluginScope() } returns CoroutineScope(Dispatchers.Unconfined)
        every { SlateAPI.anchorService() } returns null
        every { SlateAPI.displayService() } returns null
        val source = sourceWith(*permissions)
        val dispatcher = CommandDispatcher<CommandSourceStack>()
        dispatcher.root.addChild(SlateCommands.adminRoot())
        return dispatcher.execute(command, source) to source.sender
    }

    private fun sourceWith(vararg permissions: String): CommandSourceStack {
        val sender = mockk<CommandSender>()
        every { sender.hasPermission(any<String>()) } answers { permissions.contains(firstArg<String>()) }
        val source = mockk<CommandSourceStack>()
        every { source.sender } returns sender
        return source
    }
}
