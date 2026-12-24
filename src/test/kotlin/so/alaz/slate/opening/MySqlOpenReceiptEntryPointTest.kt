package so.alaz.slate.opening

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.slate.storage.DatabaseImages
import so.alaz.slate.storage.ServerTestDatabases
import so.alaz.slate.storage.TestDatabaseSource
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class MySqlOpenReceiptEntryPointTest : OpenReceiptEntryPointSuite() {
    override fun databases(): TestDatabaseSource = ServerTestDatabases(Dialect.MYSQL, server)

    companion object {
        @Container
        @JvmField
        val server: MySQLContainer<*> = DatabaseImages.mysql()
    }
}
