package so.alaz.slate.storage

class SqliteStorageTest : StorageServiceSuite() {
    override fun databases(): TestDatabaseSource = SqliteTestDatabases
}
