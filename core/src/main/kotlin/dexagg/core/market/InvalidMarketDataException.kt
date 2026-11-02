package dexagg.core.market

/** Market data that breaks a rule of the core model. This is a bug in the code that made the data. */
class InvalidMarketDataException(
    message: String,
) : IllegalArgumentException(message)
