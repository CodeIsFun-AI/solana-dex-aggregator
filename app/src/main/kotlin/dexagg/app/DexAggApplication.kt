package dexagg.app

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

/** Spring Boot start of the Solana DEX aggregator service. */
@SpringBootApplication
class DexAggApplication

fun main(args: Array<String>) {
    runApplication<DexAggApplication>(*args)
}
