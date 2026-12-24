package so.alaz.slate.opening

import so.alaz.slate.storage.SqliteTestDatabases
import so.alaz.slate.storage.TestDatabaseSource

class SqliteOpeningRaceTest : OpeningRaceSuite() {
    override fun databases(): TestDatabaseSource = SqliteTestDatabases
}
