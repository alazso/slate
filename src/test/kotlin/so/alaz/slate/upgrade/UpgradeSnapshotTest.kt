package so.alaz.slate.upgrade

import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import so.alaz.taffy.storage.Dialect

class UpgradeSnapshotTest {
    @Test
    fun `every folder under upgrade but the config-only ones holds a snapshot of the version it is named after`() {
        val folders = UpgradeSnapshot.root().listDirectoryEntries().filter { it.isDirectory() }
        val withoutSnapshot = folders.filterNot { it.resolve(UpgradeSnapshot.VALUES_FILE).isRegularFile() }.map { it.name }

        assertEquals(UpgradeSnapshot.CONFIG_ONLY, withoutSnapshot.toSet())
        UpgradeSnapshot.stored().forEach { assertEquals(it.folder.name, it.version) }
    }

    @Test
    fun `every snapshot from 0_7_0 on holds its database on each of the four databases, and 0_6_0 on SQLite and PostgreSQL`() {
        val snapshots = UpgradeSnapshot.stored()

        assertEquals(setOf(Dialect.SQLITE, Dialect.POSTGRES), snapshots.single { it.version == "0.6.0" }.databases)
        val later = snapshots.filter { UpgradeSnapshot.VERSION_ORDER.compare(it.version, "0.7.0") >= 0 }
        assertTrue(later.isNotEmpty())
        later.forEach { assertEquals(Dialect.entries.toSet(), it.databases, it.version) }
    }

    @Test
    fun `every snapshot holds config yml, crate files and the English locale`() {
        UpgradeSnapshot.stored().forEach { snapshot ->
            assertNotNull(snapshot.dataFile(UpgradeSnapshot.CONFIG), snapshot.version)
            assertTrue(snapshot.crateFiles.isNotEmpty(), snapshot.version)
            assertNotNull(snapshot.dataFile("${UpgradeSnapshot.LOCALES}/en.yml"), snapshot.version)
        }
    }

    @Test
    fun `versions sort by their numbers, each pre-release before its release`() {
        val ordered = listOf(
            "0.6.0",
            "0.7.0",
            "0.9.0",
            "0.10.0",
            "1.0.0-SNAPSHOT",
            "1.0.0-alpha",
            "1.0.0-alpha.1",
            "1.0.0-beta.1",
            "1.0.0-beta.2",
            "1.0.0-beta.10",
            "1.0.0-rc.1",
            "1.0.0",
            "1.0.1",
            "1.10.0",
        )

        assertEquals(ordered, ordered.reversed().sortedWith(UpgradeSnapshot.VERSION_ORDER))
        assertEquals(ordered, ordered.shuffled(kotlin.random.Random(70)).sortedWith(UpgradeSnapshot.VERSION_ORDER))
        assertEquals(0, UpgradeSnapshot.VERSION_ORDER.compare("1.0", "1.0.0"))
        assertEquals(0, UpgradeSnapshot.VERSION_ORDER.compare("1.0.0+build.5", "1.0.0"))
    }

    @Test
    fun `the values of this build read back from the snapshot yml they write`() {
        val values = UpgradeSnapshotWriter.VALUES

        assertEquals("1.2.3" to values, SnapshotValues.fromYaml(values.toYaml("1.2.3")))
        assertTrue(values.pendingPrizes.all { it.operation != null && it.snapshot != null })
        assertTrue(values.receipts.all { it.server == UpgradeSnapshotWriter.SERVER })
        assertTrue(values.queuedGives.isNotEmpty())
    }
}
