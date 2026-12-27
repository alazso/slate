package so.alaz.slate.upgrade

import org.junit.jupiter.api.Tag
import org.testcontainers.containers.JdbcDatabaseContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import so.alaz.slate.storage.DatabaseImages
import so.alaz.taffy.storage.Dialect

@Tag("container")
@Testcontainers
class PostgresUpgradeTest : UpgradeSuite() {
    override val dialect: Dialect = Dialect.POSTGRES

    override val server: JdbcDatabaseContainer<*> get() = container

    companion object {
        @Container
        @JvmField
        val container: PostgreSQLContainer<*> = DatabaseImages.postgres()
    }
}
