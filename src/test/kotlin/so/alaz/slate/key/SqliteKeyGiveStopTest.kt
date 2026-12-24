package so.alaz.slate.key

import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.TestDatabaseSource

class SqliteKeyGiveStopTest : KeyGiveStopSuite() {
    override fun databases(): TestDatabaseSource = SqliteTestDatabases
}
