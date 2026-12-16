package so.alaz.slate.opening

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.BooleanSupplier
import java.util.function.Supplier
import so.alaz.taffy.hooks.EconomyProvider
import so.alaz.taffy.hooks.EconomyResult
import so.alaz.taffy.platform.Dispatcher
import so.alaz.taffy.platform.FakeDispatcher
import so.alaz.taffy.platform.ThreadTag

/**
 * A [Dispatcher] that hands each task for a player's thread to [players] and every other task to [global], and tells
 * through [current] which thread the task running now was dispatched to.
 */
class SplitDispatcher(
    val players: FakeDispatcher = FakeDispatcher(),
    val global: FakeDispatcher = FakeDispatcher(),
) : Dispatcher {
    private val running = ThreadLocal<ThreadTag?>()

    /** The tag of the task running on the calling thread, or null outside one. */
    fun current(): ThreadTag? = running.get()

    /** Refuses every task from now on, as the scheduler does once Slate disables. */
    fun refuse() {
        players.refuse()
        global.refuse()
    }

    override fun <T> dispatch(tag: ThreadTag, task: Supplier<T>): CompletableFuture<T> {
        val tracked = Supplier {
            val previous = running.get()
            running.set(tag)
            try {
                task.get()
            } finally {
                running.set(previous)
            }
        }
        return if (tag is ThreadTag.Entity) players.dispatch(tag, tracked) else global.dispatch(tag, tracked)
    }
}

/**
 * A Vault economy that keeps balances in memory, on the global thread, with 2 decimal places. Each call made outside
 * a task [dispatcher] runs on [ThreadTag.GLOBAL] throws [IllegalStateException], as a Taffy economy does on the wrong
 * thread. [withdrawAnswer] and [depositAnswer] decide each result; by default the balance moves when it covers the
 * amount.
 */
class FakeVaultEconomy(
    private val dispatcher: SplitDispatcher,
    startingBalance: BigDecimal = BigDecimal("100.00"),
) : EconomyProvider {
    private val balances = HashMap<UUID, BigDecimal>()
    private val defaultBalance = startingBalance

    /** Every withdraw made, with its amount, in order. */
    val withdraws = mutableListOf<BigDecimal>()

    /** Every deposit made, with its amount, in order. */
    val deposits = mutableListOf<BigDecimal>()

    /** The number of balance reads, through [balance] and [has]. */
    var reads = 0
        private set

    /** Gives the result of a withdraw of the amount, with the start it must call first. */
    var withdrawAnswer: (UUID, BigDecimal, BooleanSupplier) -> EconomyResult = { player, amount, start ->
        if (!start.asBoolean) {
            EconomyResult.of(EconomyResult.Status.NOT_STARTED)
        } else if (balanceOf(player) < amount) {
            EconomyResult.of(EconomyResult.Status.INSUFFICIENT)
        } else {
            balances[player] = balanceOf(player) - amount
            EconomyResult.ok()
        }
    }

    /** Gives the result of a deposit of the amount. */
    var depositAnswer: (UUID, BigDecimal) -> EconomyResult = { player, amount ->
        balances[player] = balanceOf(player) + amount
        EconomyResult.ok()
    }

    fun balanceOf(player: UUID): BigDecimal = balances[player] ?: defaultBalance

    override fun scale(): Int = 2

    override fun thread(player: UUID): ThreadTag = ThreadTag.GLOBAL

    override fun balance(player: UUID): BigDecimal {
        checkThread()
        reads++
        return balanceOf(player)
    }

    override fun has(player: UUID, amount: BigDecimal): Boolean {
        checkThread()
        reads++
        return balanceOf(player) >= amount.setScale(scale(), RoundingMode.HALF_EVEN)
    }

    override fun withdraw(player: UUID, amount: BigDecimal, start: BooleanSupplier): EconomyResult {
        checkThread()
        withdraws += amount
        return withdrawAnswer(player, amount, start)
    }

    override fun deposit(player: UUID, amount: BigDecimal): EconomyResult {
        checkThread()
        deposits += amount
        return depositAnswer(player, amount)
    }

    override fun probe(): String = "fake Vault economy"

    override fun format(amount: BigDecimal): String = "$" + amount.setScale(2, RoundingMode.HALF_EVEN).toPlainString()

    private fun checkThread() {
        check(dispatcher.current() == ThreadTag.GLOBAL) { "called on ${dispatcher.current()}, not on GLOBAL" }
    }
}
