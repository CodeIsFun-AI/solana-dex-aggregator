package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode

/**
 * One stream request the fake server received (architecture.md 4.4, row "Kept requests"): its [method], and its
 * [params] as JSON, or `null` when the request had none.
 */
data class StreamRequest(
    val method: String,
    val params: JsonNode?,
)
