package dexagg.app.web

import com.fasterxml.jackson.annotation.JsonInclude
import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.cfg.DateTimeFeature
import java.util.TimeZone

/**
 * JSON rules of the API (technical-standards.md 13, architecture.md 8.4):
 * field names in `camelCase`, a `null` field is written as `null` (never left out),
 * and points in time as ISO-8601 text in UTC.
 */
@Configuration(proxyBeanMethods = false)
class ApiJsonConfiguration {
    @Bean
    fun apiJsonMapperCustomizer(): JsonMapperBuilderCustomizer =
        JsonMapperBuilderCustomizer { builder ->
            builder
                .propertyNamingStrategy(PropertyNamingStrategies.LOWER_CAMEL_CASE)
                .changeDefaultPropertyInclusion { JsonInclude.Value.construct(JsonInclude.Include.ALWAYS, JsonInclude.Include.ALWAYS) }
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(DateTimeFeature.WRITE_DATES_WITH_CONTEXT_TIME_ZONE)
                .defaultTimeZone(TimeZone.getTimeZone("UTC"))
        }
}
