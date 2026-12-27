package so.alaz.slate.upgrade

import org.testcontainers.containers.JdbcDatabaseContainer
import so.alaz.taffy.storage.Dialect

class SqliteUpgradeTest : UpgradeSuite() {
    override val dialect: Dialect = Dialect.SQLITE

    override val server: JdbcDatabaseContainer<*>? = null
}
