package dexagg.solana.dex.token

import java.util.Base64

/** Loads the real mainnet account fixtures of `src/test/resources/fixtures` (each file names its source and slot). */
internal object TokenFixtures {
    fun load(name: String): ByteArray {
        val text =
            checkNotNull(TokenFixtures::class.java.getResourceAsStream("/fixtures/$name.b64")) { "Missing fixture $name" }
                .bufferedReader()
                .readLines()
                .filterNot { it.startsWith("#") || it.isBlank() }
                .joinToString("")
        return Base64.getDecoder().decode(text)
    }
}
