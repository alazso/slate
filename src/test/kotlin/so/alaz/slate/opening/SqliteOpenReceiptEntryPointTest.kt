package so.alaz.slate.opening

import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.TestDatabaseSource

class SqliteOpenReceiptEntryPointTest : OpenReceiptEntryPointSuite() {
    override fun databases(): TestDatabaseSource = SqliteTestDatabases
}
