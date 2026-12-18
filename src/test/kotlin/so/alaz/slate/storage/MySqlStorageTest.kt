package so.alaz.slate.storage

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.taffy.storage.Dialect

@Tag("database")
@Tag("container")
@Testcontainers
class MySqlStorageTest : StorageServiceSuite() {
    override fun databases(): TestDatabaseSource = ServerTestDatabases(Dialect.MYSQL, server)

    companion object {
        @Container
        @JvmField
        val server: MySQLContainer<*> = DatabaseImages.mysql()
    }
}
