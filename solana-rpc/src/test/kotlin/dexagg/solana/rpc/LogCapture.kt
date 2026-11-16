package dexagg.solana.rpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

/** One collected log line: its level and its text. */
internal data class LogLine(
    val level: Level,
    val text: String,
)

/**
 * Collects the log lines of the logger of one class for the time of a test (ADR-018,
 * `technical-standards.md` 8). Lines at `DEBUG` too.
 *
 * Use it with `use` (or call [close] in a `finally`): it always puts the logger back as it was, its old level
 * and no appender of its own, also when the test fails.
 *
 * The lines are safe to read from the test thread while logging threads add more.
 */
internal class LogCapture private constructor(
    private val logger: Logger,
    private val appender: ListAppender<ILoggingEvent>,
    private val oldLevel: Level?,
) : AutoCloseable {
    /** The lines collected so far, oldest first. */
    val lines: List<LogLine>
        get() = appender.list.map { LogLine(it.level, it.formattedMessage) }

    /** The texts collected so far, oldest first. */
    val texts: List<String>
        get() = lines.map { it.text }

    override fun close() {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = oldLevel
    }

    companion object {
        /** Starts collecting the lines of the logger of [type]. */
        fun of(type: Class<*>): LogCapture {
            val logger = LoggerFactory.getLogger(type) as Logger
            val appender =
                ListAppender<ILoggingEvent>().apply {
                    // Log lines come from other threads (for example the stream callbacks), so a thread-safe list.
                    list = CopyOnWriteArrayList()
                }
            val capture = LogCapture(logger, appender, logger.level)
            appender.start()
            logger.addAppender(appender)
            logger.level = Level.DEBUG
            return capture
        }
    }
}
