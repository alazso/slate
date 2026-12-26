package so.alaz.slate.crate

import io.mockk.every
import java.io.File
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import so.alaz.slate.api.SlateAPI

/**
 * A [CrateWriter] of [manager] that keeps [versions] versions of each file in `backups/crates` under [dataFolder],
 * runs [beforeRead] before each reload reads its files, and runs its file work and its reloads on the calling thread.
 */
internal fun testCrateWriter(
    manager: CrateManager,
    dataFolder: Path,
    versions: Int = 20,
    beforeRead: suspend (Collection<File>) -> Unit = {},
    refresh: () -> Unit = {},
): CrateWriter =
    CrateWriter(
        manager,
        dataFolder.resolve(CrateManager.VERSIONS_FOLDER),
        { versions },
        Dispatchers.Unconfined,
        Dispatchers.Unconfined,
        beforeRead,
        refresh,
    )

/**
 * Makes the mocked [SlateAPI] give [testCrateWriter] of [manager] and a plugin scope that runs what it launches on the
 * calling thread until its first suspension, so a command that writes a crate file has written it when it returns.
 * Call after `mockkObject(SlateAPI)`.
 */
internal fun mockCrateWrites(manager: CrateManager, dataFolder: Path): CrateWriter {
    val writer = testCrateWriter(manager, dataFolder)
    every { SlateAPI.crateWriter() } returns writer
    every { SlateAPI.pluginScope() } returns CoroutineScope(Dispatchers.Unconfined)
    return writer
}
