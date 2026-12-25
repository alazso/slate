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
                SnapshotItem.Unbuilt(PrizeItem(material = "DIAMOND", itemModel = "minecraft:heart_of_the_sea")),
                SnapshotItem.Unbuilt(PrizeItem(material = "STONE")),
            ),
            commands = listOf("give %player% diamond", "say \"quoted\" \\ back"),
        )

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
    }

    @Test
    fun `a stack whose placeholders were filled in reads back filled and one written without the flag reads back unfilled`() {
        val snapshot = PrizeSnapshot(items = listOf(SnapshotItem.Stack("AAEC", 36, filled = true), SnapshotItem.Stack("AAED", 2)))

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
        assertEquals(
            """{"items":[{"stack":"AAEC","amount":36,"filled":true},{"stack":"AAED","amount":2}],"commands":[]}""",
            SnapshotJson.write(snapshot),
        )
        assertEquals(
            PrizeSnapshot(items = listOf(SnapshotItem.Stack("AAEC", 36))),
            SnapshotJson.read("""{"items":[{"stack":"AAEC","amount":36}],"commands":[]}"""),
        )
    }

    @Test
    fun `the messages of a snapshot read back and a snapshot without messages writes none`() {
        val snapshot = PrizeSnapshot(commands = listOf("say hi"), messages = listOf("<green>You won", "<gray>\"quoted\""))

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
        assertEquals("""{"items":[],"commands":["say hi"]}""", SnapshotJson.write(PrizeSnapshot(commands = listOf("say hi"))))
    }

    @Test
    fun `the broadcast of a snapshot reads back and a snapshot without one writes none`() {
        val snapshot = PrizeSnapshot(messages = listOf("<green>You won"), broadcast = "<gold>%player%</gold> won \"it\"")

        assertEquals(snapshot, SnapshotJson.read(SnapshotJson.write(snapshot)))
        assertEquals(PrizeSnapshot(broadcast = "<gold>won"), SnapshotJson.read("""{"items":[],"commands":[],"broadcast":"<gold>won"}"""))
        assertNull(SnapshotJson.read("""{"items":[],"commands":["say hi"]}""")?.broadcast)
    }

    @Test
    fun `a snapshot that owes only its broadcast is not empty`() {
        assertEquals(false, PrizeSnapshot(broadcast = "<gold>won").isEmpty())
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

    @Test
    fun `a definition stores a serialized reference as its bare base64 and any other value as it is`() {
        val stored = listOf("serialized:c3dvcmQ=", "c3dvcmQ=", "serialized:", "serialized: ").map { serialized ->
            val snapshot = PrizeSnapshot(items = listOf(SnapshotItem.Unbuilt(PrizeItem(serialized = serialized))))
            (SnapshotJson.read(SnapshotJson.write(snapshot))!!.items.single() as SnapshotItem.Unbuilt).item.serialized
        }

        assertEquals(listOf("c3dvcmQ=", "c3dvcmQ=", "serialized:", "serialized: "), stored)
    }
}
