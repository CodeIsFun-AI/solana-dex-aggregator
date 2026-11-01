package dexagg.testsupport.fakerpc

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal object Json {
    val mapper: JsonMapper = JsonMapper.builder().build()

    fun requiredLong(
        node: JsonNode,
        field: String,
        what: String,
    ): Long {
        val value = node.get(field)
        require(value != null && value.isIntegralNumber && value.canConvertToLong() && value.longValue() >= 0) {
            "$what field '$field' must be a whole number, 0 or more."
        }
        return value.longValue()
    }

    fun requiredString(
        node: JsonNode,
        field: String,
        what: String,
    ): String {
        val value = node.get(field)
        require(value != null && value.isString) { "$what field '$field' must be a text." }
        return value.stringValue()
    }
}
