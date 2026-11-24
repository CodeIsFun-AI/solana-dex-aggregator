package dexagg.app

import dexagg.solana.indexer.Indexer
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.ConfigurableApplicationContext

/** Spring Boot start of the Solana DEX aggregator service. */
@SpringBootApplication
class DexAggApplication

private val log = LoggerFactory.getLogger(DexAggApplication::class.java)

fun main(args: Array<String>) {
    startService(args)
}

/**
 * Starts the service and then the indexer (architecture.md 7.8): the settings checks (configuration binding) and the
 * database setup (Flyway) have run by the time the context is ready. A store that cannot be read stops the start.
 */
fun startService(args: Array<String>): ConfigurableApplicationContext {
    val context = runApplication<DexAggApplication>(*args)
    try {
        context.getBean(Indexer::class.java).start()
    } catch (e: Exception) {
        log.error("The indexer could not start; the service stops: {}", e.toString())
        context.close()
        throw e
    }
    return context
}
