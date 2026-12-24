package so.alaz.slate.opening

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import so.alaz.slate.crate.PrizeItem
import so.alaz.slate.storage.DeliveryStep
import so.alaz.slate.storage.DeliveryStepStatus
import so.alaz.slate.storage.PrizeSnapshot
import so.alaz.slate.storage.SnapshotItem

class RecoveredPlanTest {
    private val diamond = PrizeItem("DIAMOND", amount = 64)
    private val emerald = PrizeItem("EMERALD", amount = 3)
    private val snapshot = PrizeSnapshot(
        items = listOf(SnapshotItem.Unbuilt(diamond), SnapshotItem.Unbuilt(emerald)),
        commands = listOf("first %player%", "second %player%", "third %player%"),
        messages = listOf("You won"),
    )

    @Test
    fun `a broadcast that never started is kept pending, and one that was sent or started is not`() {
        val announced = snapshot.copy(broadcast = "<gold>%player% won")
        fun step(status: DeliveryStepStatus) = listOf(
            DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.CONFIRMED, "1 message(s)"),
            DeliveryStep(DeliveryStep.BROADCAST, status, "broadcast"),
        )

        val planned = RecoveredPlan.of(step(DeliveryStepStatus.PLANNED), announced)
        assertEquals(PrizeSnapshot(broadcast = "<gold>%player% won"), planned.pending)
        assertEquals(DeliveryStepStatus.PENDING, planned.steps.last().status)

        for (status in listOf(DeliveryStepStatus.CONFIRMED, DeliveryStepStatus.ATTEMPTED, DeliveryStepStatus.FAILED)) {
            val plan = RecoveredPlan.of(step(status), announced)
            assertEquals(PrizeSnapshot(), plan.pending, "a $status broadcast")
            assertEquals(status, plan.steps.last().status)
        }
    }

    @Test
    fun `steps that never started are kept pending and planned grants are paid, while started steps stay unknown`() {
        val steps = listOf(
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 1: DIAMOND x40"),
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PENDING, "item 1: DIAMOND x24"),
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.PLANNED, "item 2: EMERALD"),
            DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.CONFIRMED, "5"),
            DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.PLANNED, "7"),
            DeliveryStep(DeliveryStep.MESSAGES, DeliveryStepStatus.PLANNED, "1 message(s)"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "first %player%"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.ATTEMPTED, "second %player%"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.PLANNED, "third %player%"),
        )

        val plan = RecoveredPlan.of(steps, snapshot)

        assertEquals(
            PrizeSnapshot(
                items = listOf(SnapshotItem.Unbuilt(diamond, 24), SnapshotItem.Unbuilt(emerald)),
                commands = listOf("third %player%"),
                messages = listOf("You won"),
            ),
            plan.pending,
        )
        assertEquals(listOf(4), plan.grantsToPay)
        assertEquals(
            listOf(
                DeliveryStepStatus.CONFIRMED,
                DeliveryStepStatus.PENDING,
                DeliveryStepStatus.PENDING,
                DeliveryStepStatus.CONFIRMED,
                DeliveryStepStatus.ATTEMPTED,
                DeliveryStepStatus.PENDING,
                DeliveryStepStatus.CONFIRMED,
                DeliveryStepStatus.ATTEMPTED,
                DeliveryStepStatus.PENDING,
            ),
            plan.steps.map { it.status },
        )
    }

    @Test
    fun `a delivery whose every step ended keeps nothing pending and pays nothing`() {
        val steps = listOf(
            DeliveryStep(DeliveryStep.ITEM, DeliveryStepStatus.CONFIRMED, "item 1: DIAMOND x64"),
            DeliveryStep(DeliveryStep.CURRENCY_GRANT, DeliveryStepStatus.FAILED, "7"),
            DeliveryStep(DeliveryStep.COMMAND, DeliveryStepStatus.CONFIRMED, "first %player%"),
        )

        val plan = RecoveredPlan.of(steps, snapshot)

        assertEquals(PrizeSnapshot(), plan.pending)
        assertEquals(emptyList<Int>(), plan.grantsToPay)
        assertEquals(steps, plan.steps)
    }
}
