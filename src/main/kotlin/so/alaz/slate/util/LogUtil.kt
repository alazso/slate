package so.alaz.slate.util

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import java.util.logging.Logger
import so.alaz.slate.config.ValidationError
import so.alaz.slate.config.ValidationWarning
import so.alaz.taffy.platform.ErrorReports

/**
 * Slate's console logger and the path from a caught error to [ErrorReports].
 *
 * A source key passed to [error], [warn] or [unhandled] is a constant of the plugin: it may leave the server as it is, so
 * it never holds a player name, a UUID, an address or a world name.
 *
 * Thread-safe: every method may be called from any thread.
 */
object LogUtil {
    private const val REPEAT_WINDOW_MILLIS = 60_000L
    private const val SLATE_PACKAGE = "so.alaz.slate."
    private const val RELOCATED_PACKAGE = "so.alaz.slate.libs."

    private class RepeatWindow(
        val source: String,
        val errorClass: String,
        val firstMessage: String,
        val startedAt: Long,
    ) {
        val repeats = AtomicInteger()
    }

    @Volatile
    private var logger: Logger = Logger.getLogger("Slate")

    @Volatile
    private var errorReports: ErrorReports? = null

    @Volatile
    private var debugEnabledProvider: () -> Boolean = { false }

    @Volatile
    private var currentTimeMillis: () -> Long = System::currentTimeMillis

    private val repeatWindows = ConcurrentHashMap<String, RepeatWindow>()

    fun init(
        logger: Logger,
        errorReports: ErrorReports,
        currentTimeMillis: () -> Long = System::currentTimeMillis,
        debugEnabledProvider: () -> Boolean = { false },
    ) {
        this.logger = logger
        this.errorReports = errorReports
        this.debugEnabledProvider = debugEnabledProvider
        this.currentTimeMillis = currentTimeMillis
        repeatWindows.clear()
    }

    /** The logger [init] was last given, for a library call that logs through a [Logger] of its own. */
    fun logger(): Logger = logger

    fun info(message: String) = log(Level.INFO, message)
    fun warn(message: String) = log(Level.WARNING, message)

    /**
     * Logs [message] as a warning with the stack trace of [cause] and reports [cause] as handled under [source]. Each
     * call logs, without the repeat counting of [error], so a caller logs through it only an error that cannot repeat
     * every tick.
     */
    fun warn(source: String, message: String, cause: Throwable) {
        logEndedRepeats(currentTimeMillis())
        logger.log(Level.WARNING, message, cause)
        errorReports?.report(source, cause)
    }

    /** Logs [message] as an error that has no throwable, and reports nothing. */
    fun error(message: String) = log(Level.SEVERE, message)

    /**
     * Logs [message] with the stack trace of [cause] and reports [cause] as handled under [source].
     *
     * An error repeats an earlier one when it has the same [source] and exception class, was thrown at the same
     * frame of Slate's code, and was logged from the same method. A repeat within a minute of the logged error is reported but not logged; the number
     * of such repeats is logged on one line before the first line [LogUtil] logs after that minute, or by
     * [flushRepeats].
     */
    fun error(source: String, message: String, cause: Throwable) {
        logUnlessRepeat(source, message, cause)
        errorReports?.report(source, cause)
    }

    /**
     * Logs [message] with the stack trace of [cause] and reports [cause] as unhandled under [source], for an
     * error nothing in Slate caught. Logs and counts repeats as [error] does.
     */
    fun unhandled(source: String, message: String, cause: Throwable) {
        logUnlessRepeat(source, message, cause)
        errorReports?.reportUnhandled(source, cause)
    }

    fun debug(message: String) {
        if (debugEnabledProvider()) {
            log(Level.INFO, "[DEBUG] $message")
        }
    }

    /**
     * Logs [error] as `[Config] <file> :: <key> :: <message>`, without the key part when [ValidationError.keyPath] is
     * blank.
     */
    fun validationError(error: ValidationError) {
        val suggestion = error.suggestion?.let { " Suggestion: $it" }.orEmpty()
        val key = error.keyPath.takeIf { it.isNotBlank() }?.let { "$it :: " }.orEmpty()
        error("[Config] ${error.filePath} :: $key${error.message}$suggestion")
    }

    fun validationWarning(warning: ValidationWarning) {
        warn("[Config] ${warning.filePath} :: ${warning.keyPath} :: ${warning.message}")
    }

    /** Logs the number of repeats counted so far for every error, and logs the next occurrence of each again. */
    fun flushRepeats() {
        repeatWindows.forEach { (key, window) ->
            if (repeatWindows.remove(key, window)) logRepeats(window)
        }
    }

    private fun log(level: Level, message: String) {
        logEndedRepeats(currentTimeMillis())
        logger.log(level, message)
    }

    private fun logUnlessRepeat(source: String, message: String, cause: Throwable) {
        val now = currentTimeMillis()
        logEndedRepeats(now)
        val key = "$source ${cause.javaClass.name} ${throwingSlateFrame(cause)} ${callerOf()}"
        var ended: RepeatWindow? = null
        var repeat = false
        repeatWindows.compute(key) { _, window ->
            if (window != null && now - window.startedAt < REPEAT_WINDOW_MILLIS) {
                window.repeats.incrementAndGet()
                repeat = true
                window
            } else {
                ended = window
                RepeatWindow(source, cause.javaClass.name, message, now)
            }
        }
        ended?.let(::logRepeats)
        if (!repeat) {
            logger.log(Level.SEVERE, message, cause)
        }
    }

    private fun logEndedRepeats(now: Long) {
        repeatWindows.forEach { (key, window) ->
            if (now - window.startedAt >= REPEAT_WINDOW_MILLIS && repeatWindows.remove(key, window)) {
                logRepeats(window)
            }
        }
    }

    /**
     * The first frame of [cause] in Slate's own code, skipping libraries relocated under so.alaz.slate.libs, or the
     * first frame of [cause] when none is in Slate's code.
     */
    private fun throwingSlateFrame(cause: Throwable): StackTraceElement? =
        cause.stackTrace.firstOrNull {
            it.className.startsWith(SLATE_PACKAGE) && !it.className.startsWith(RELOCATED_PACKAGE)
        } ?: cause.stackTrace.firstOrNull()

    /** The class and method that called into [LogUtil]. */
    private fun callerOf(): String =
        StackWalker.getInstance().walk { frames ->
            frames.filter { it.className != LogUtil::class.java.name }
                .findFirst()
                .map { "${it.className}.${it.methodName}" }
                .orElse("")
        }

    private fun logRepeats(window: RepeatWindow) {
        val repeats = window.repeats.get()
        if (repeats == 0) return
        logger.severe(
            "${window.firstMessage} :: repeated $repeats more time(s) within a minute " +
                "(${window.errorClass} under '${window.source}'), not logged again",
        )
    }
}
