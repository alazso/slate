package so.alaz.slate.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.item.CustomItemReference

class SnapshotJsonTest {
    @Test
    fun `a snapshot reads back as it was written`() {
        val snapshot = PrizeSnapshot(
            items = listOf(
                SnapshotItem.Stack("AAEC", 37),
                SnapshotItem.Unbuilt(
                    PrizeItem(
                        material = "DIAMOND_SWORD",
                        amount = 3,
                        customItem = CustomItemReference.parse("itemsadder:gems:ruby"),
                        serialized = "c3dvcmQ=",
                        customModelData = listOf(1f, 2.5f),
                        pdc = mapOf("slate:a" to "1", "slate:b" to "two"),
                    ),
                    amount = 2,
                ),
                SnapshotItem.Unbuilt(PrizeItem(material = "STONE")),
            ),
            commands = listOf("give %player% diamond", "say \"quoted\" \\ back"),
        )

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
    }

    @Test
    fun `the messages of a snapshot read back and a snapshot without messages writes none`() {
        val snapshot = PrizeSnapshot(commands = listOf("say hi"), messages = listOf("<green>You won", "<gray>\"quoted\""))

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
        assertEquals("""{"items":[],"commands":["say hi"]}""", SnapshotJson.write(PrizeSnapshot(commands = listOf("say hi"))))
    }

    @Test
    fun `no snapshot is stored as null`() {
        assertNull(SnapshotJson.write(null))
        assertNull(SnapshotJson.read(null))
        assertNull(SnapshotJson.read(" "))
    }

    @Test
    fun `a custom item reference that names no known plugin is read as an ignored item id`() {
        val text = """{"items":[{"item":{"material":"PAPER","amount":1,"customItem":"gone:ruby"}}],"commands":[]}"""

        val read = SnapshotJson.read(text)

        assertEquals(
            PrizeSnapshot(items = listOf(SnapshotItem.Unbuilt(PrizeItem(material = "PAPER", ignoredItemId = "gone:ruby")))),
            read,
        )
        assertEquals(read, SnapshotJson.read(SnapshotJson.write(read)))
    }

    @Test
    fun `an ignored item id that names a known plugin stays ignored`() {
        val snapshot = PrizeSnapshot(
            items = listOf(SnapshotItem.Unbuilt(PrizeItem(material = "PAPER", ignoredItemId = "itemsadder:ruby"))),
        )

        val read = SnapshotJson.read(SnapshotJson.write(snapshot))

        assertEquals(snapshot, read)
        assertNull((read!!.items.single() as SnapshotItem.Unbuilt).item.customItem)
    }
}
