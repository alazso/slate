package so.alaz.slate.opening

import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.TestDatabaseSource

class SqliteOpenRecoveryStageTest : OpenRecoveryStageSuite() {
    override fun databases(): TestDatabaseSource = SqliteTestDatabases
}
