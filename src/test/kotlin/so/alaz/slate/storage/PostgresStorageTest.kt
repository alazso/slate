package so.alaz.slate.storage

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class PostgresStorageTest : StorageServiceSuite() {
    override fun databases(): TestDatabaseSource = ServerTestDatabases(Dialect.POSTGRES, server)

    companion object {
        @Container
        @JvmField
        val server: PostgreSQLContainer<*> = DatabaseImages.postgres()
    }
}
