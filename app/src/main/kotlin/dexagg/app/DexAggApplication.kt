package dexagg.app

import dexagg.app.settings.NetworkProperties
import dexagg.app.store.SavedDataNetworkException
import dexagg.app.store.SavedDataNetworkGuard
import dexagg.solana.indexer.Indexer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.ConfigurableApplicationContext
import kotlin.system.exitProcess

/** Spring Boot start of the Solana DEX aggregator service. */
@SpringBootApplication
class DexAggApplication

private val log = LoggerFactory.getLogger(DexAggApplication::class.java)

fun main(args: Array<String>) {
    try {
        startService(args)
    } catch (_: SavedDataNetworkException) {
        // The guard logged the plain message. The service stops without a stack trace (architecture.md 3.2).
        exitProcess(1)
    }
}

/**
 * Starts the service and then the indexer (architecture.md 7.8): the settings checks (configuration binding) and the
 * database setup (Flyway) have run by the time the context is ready. The network guard (13.6) runs next, so the saved
 * data is checked before the indexer starts. A store that cannot be read stops the start.
 */
fun startService(args: Array<String>): ConfigurableApplicationContext {
    val context = runApplication<DexAggApplication>(*args)
    try {
        context
            .getBean(SavedDataNetworkGuard::class.java)
            .check(context.getBean(NetworkProperties::class.java).selected)
        context.getBean(Indexer::class.java).start()
    } catch (e: SavedDataNetworkException) {
        // The start stops with a plain message, as a settings failure does (architecture.md 3.2, 13.6).
        log.error(
            "APPLICATION FAILED TO START\n\nDescription:\n\n{}\n\nAction:\n\n{}",
            e.description,
            e.action,
        )
        context.close()
        throw e
    } catch (e: Exception) {
        log.error("The indexer could not start; the service stops: {}", e.toString())
        context.close()
        throw e
    }
    return context
}
