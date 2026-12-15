package so.alaz.slate.storage

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.MariaDBContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class MariaDbStorageTest : StorageServiceSuite() {
    override fun databases(): TestDatabaseSource = ServerTestDatabases(Dialect.MARIADB, server)

    companion object {
        @Container
        @JvmField
        val server: MariaDBContainer<*> = DatabaseImages.mariadb()
    }
}
