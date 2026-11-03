package dexagg.testsupport.fakerpc

import java.nio.file.Path
import kotlin.system.exitProcess

internal data class MainOptions(
    val port: Int,
    val snapshot: Path,
    val wsPort: Int = 0,
)

private const val USAGE = "Usage: fake-rpc --port <port> --snapshot <file> [--ws-port <port>]"

internal fun parseArguments(args: Array<String>): MainOptions {
    var port: Int? = null
    var snapshot: Path? = null
    var wsPort = 0
    var index = 0
    while (index < args.size) {
        val name = args[index]
        val value = args.getOrNull(index + 1) ?: throw IllegalArgumentException("Argument $name needs a value.")
        when (name) {
            "--port" -> {
                port = value.toIntOrNull()?.takeIf { it in 0..65535 }
                    ?: throw IllegalArgumentException("Argument --port must be a port number from 0 to 65535, not '$value'.")
            }

            "--ws-port" -> {
                wsPort = value.toIntOrNull()?.takeIf { it in 0..65535 }
                    ?: throw IllegalArgumentException("Argument --ws-port must be a port number from 0 to 65535, not '$value'.")
            }

            "--snapshot" -> {
                snapshot = Path.of(value)
            }

            else -> {
                throw IllegalArgumentException("Unknown argument $name.")
            }
        }
        index += 2
    }
    return MainOptions(
        port = port ?: throw IllegalArgumentException("Argument --port is missing."),
        snapshot = snapshot ?: throw IllegalArgumentException("Argument --snapshot is missing."),
        wsPort = wsPort,
    )
}

/** Starts one fake Solana RPC provider for QA: `--port <port> --snapshot <file>`, and `--ws-port <port>` for the stream (default: a free port). It runs until stopped. */
fun main(args: Array<String>) {
    val server =
        try {
            val options = parseArguments(args)
            FakeRpcServer.start(Snapshot.load(options.snapshot), options.port, options.wsPort)
        } catch (e: Exception) {
            System.err.println("Fake RPC server did not start: ${e.message}")
            System.err.println(USAGE)
            exitProcess(2)
        }
    Runtime.getRuntime().addShutdownHook(Thread { server.stop() })
    println("Fake Solana RPC server listens on ${server.url} (admin endpoints under ${server.url}admin/)")
    println("Fake Solana stream listens on ${server.wsUrl}")
}
