package so.alaz.slate.upgrade

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.containers.MySQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.slate.storage.DatabaseImages
import so.alaz.taffy.storage.Dialect

@Tag("container")
@Testcontainers
class MySqlUpgradeTest : UpgradeSuite() {
    override val dialect: Dialect = Dialect.MYSQL

    override val server: JdbcDatabaseContainer<*> get() = container

    companion object {
        @Container
        @JvmField
        val container: MySQLContainer<*> = DatabaseImages.mysql()
    }
}
