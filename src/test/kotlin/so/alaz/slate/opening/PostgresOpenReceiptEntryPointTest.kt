package so.alaz.slate.opening

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.slate.storage.DatabaseImages
import so.alaz.slate.storage.ServerTestDatabases
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class PostgresOpenReceiptEntryPointTest : OpenReceiptEntryPointSuite() {
    override fun databases(): TestDatabaseSource = ServerTestDatabases(Dialect.POSTGRES, server)

    companion object {
        @Container
        @JvmField
        val server: PostgreSQLContainer<*> = DatabaseImages.postgres()
    }
}
