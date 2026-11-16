package dexagg.solana.rpc

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A class of its own, so that its logger in these tests is used by nothing else. */
private class LogProbe

/** Tests of [LogCapture] (SOLANADEXA-83, ADR-018). */
class LogCaptureTest {
    private val logger = LoggerFactory.getLogger(LogProbe::class.java) as Logger
    private val oldLevel = logger.level

    @AfterTest
    fun tearDown() {
        logger.level = oldLevel
        appenders().filter { it is ListAppender<*> }.forEach { logger.detachAppender(it) }
    }

    private fun appenders(): List<Appender<ILoggingEvent>> = logger.iteratorForAppenders().asSequence().toList()

    private fun hasListAppender(): Boolean = logger.iteratorForAppenders().asSequence().any { it is ListAppender<*> }

    @Test
    fun `collects the lines of the class at DEBUG too`() {
        logger.level = Level.INFO
        LogCapture.of(LogProbe::class.java).use { logs ->
            assertEquals(Level.DEBUG, logger.level, "the capture turns DEBUG on")
            assertTrue(hasListAppender(), "the capture attaches its appender")
            logger.debug("a detail")
            logger.info("a change")
            logger.warn("a handled failure")
            assertEquals(
                listOf(
                    LogLine(Level.DEBUG, "a detail"),
                    LogLine(Level.INFO, "a change"),
                    LogLine(Level.WARN, "a handled failure"),
                ),
                logs.lines,
            )
            assertEquals(listOf("a detail", "a change", "a handled failure"), logs.texts)
        }
    }

    @Test
    fun `puts the old level and appenders back after use`() {
        logger.level = Level.INFO
        val appendersBefore = appenders()
        LogCapture.of(LogProbe::class.java).use { logs ->
            logger.info("a line")
            assertTrue(logs.texts.isNotEmpty())
        }
        assertEquals(Level.INFO, logger.level)
        assertFalse(hasListAppender(), "the appender of the capture is gone")
        assertEquals(appendersBefore, appenders())
    }

    @Test
    fun `puts the old level back when the test fails`() {
        logger.level = Level.INFO
        assertFailsWith<IllegalStateException> {
            LogCapture.of(LogProbe::class.java).use {
                logger.info("a line")
                throw IllegalStateException("the test fails")
            }
        }
        assertEquals(Level.INFO, logger.level)
        assertFalse(hasListAppender(), "the appender of the capture is gone")
    }

    @Test
    fun `a logger without a level of its own gets its level back as it was`() {
        logger.level = null
        LogCapture.of(LogProbe::class.java).use { logger.debug("a line") }
        assertEquals(null, logger.level, "the logger inherits its level again")
        assertFalse(hasListAppender())
    }
}
