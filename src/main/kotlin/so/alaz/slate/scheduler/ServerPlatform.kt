package so.alaz.slate.scheduler

import so.alaz.taffy.platform.Scheduler

/** The server Slate runs on, as the startup line and `/slate debug scheduler` name it. */
enum class ServerPlatform {
    PAPER,
    PURPUR,
    FOLIA,
    ;

    companion object {
        private const val PURPUR_MARKER = "org.purpurmc.purpur.PurpurConfig"

        /** [FOLIA] when [mode] is Folia, otherwise [PURPUR] when [purpur] holds, otherwise [PAPER]. */
        fun of(mode: Scheduler.Mode, purpur: Boolean = classExists(PURPUR_MARKER)): ServerPlatform = when {
            mode == Scheduler.Mode.FOLIA -> FOLIA
            purpur -> PURPUR
            else -> PAPER
        }

        private fun classExists(name: String): Boolean = try {
            Class.forName(name)
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }
}
