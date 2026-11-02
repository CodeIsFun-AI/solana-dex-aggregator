package dexagg.solana.dex.token

/** The symbol rule of architecture.md 6.2 (PD-12, PD-13). */
object TokenSymbol {
    /**
     * Gives the symbol: the first found of the Token-2022 [mintMetadataSymbol] and the [metaplexSymbol] wins
     * (`null` means not found); with none, the symbol is empty. `\u0000` characters and spaces at the ends are removed.
     */
    fun resolve(
        mintMetadataSymbol: String?,
        metaplexSymbol: String?,
    ): String = clean(mintMetadataSymbol ?: metaplexSymbol ?: "")

    /** Removes `\u0000` characters and spaces at both ends of [raw]. */
    fun clean(raw: String): String = raw.trim { it == '\u0000' || it == ' ' }
}
