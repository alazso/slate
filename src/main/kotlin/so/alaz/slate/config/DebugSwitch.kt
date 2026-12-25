package so.alaz.slate.config

/**
 * Whether debug mode is on, which makes [so.alaz.slate.util.LogUtil.debug] log its lines. `/slate debug toggle` flips
 * it, and [ConfigManager] sets it to the `debug` value of `config.yml` at startup and on a reload that reads another
 * `debug` value than the load before it, so a reload of a file whose `debug` is unchanged keeps the switch as it is.
 *
 * Thread-safe: every member may be used from any thread.
 */
class DebugSwitch(initial: Boolean = false) {
    @Volatile
    private var on: Boolean = initial

    val isOn: Boolean get() = on

    @Synchronized
    fun set(on: Boolean) {
        this.on = on
    }

    /** Turns debug mode off when it is on and on when it is off, and returns whether it is now on. */
    @Synchronized
    fun toggle(): Boolean {
        on = !on
        return on
    }
}
