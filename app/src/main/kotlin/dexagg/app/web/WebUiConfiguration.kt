package dexagg.app.web

import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource
import org.springframework.core.io.Resource
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.servlet.resource.PathResourceResolver

/**
 * Serves the built web UI from `classpath:/static/` (ADR-006, architecture.md 9.1).
 *
 * A GET path that is not under `/api` and is not a file gives `index.html`, so a page address
 * works when it is typed. A path under `/api` never gives `index.html`: with no endpoint for it,
 * Spring answers 404.
 */
@Configuration(proxyBeanMethods = false)
class WebUiConfiguration : WebMvcConfigurer {
    override fun addResourceHandlers(registry: ResourceHandlerRegistry) {
        registry
            .addResourceHandler("/**")
            .addResourceLocations(STATIC_LOCATION)
            .resourceChain(true)
            .addResolver(IndexFallbackResolver())
    }

    private class IndexFallbackResolver : PathResourceResolver() {
        override fun getResource(
            resourcePath: String,
            location: Resource,
        ): Resource? {
            if (resourcePath == "api" || resourcePath.startsWith("api/")) return null
            val file = super.getResource(resourcePath, location)
            if (file != null) return file
            val index = ClassPathResource(STATIC_LOCATION.removePrefix("classpath:") + "index.html")
            return if (index.isReadable) index else null
        }
    }

    private companion object {
        const val STATIC_LOCATION = "classpath:/static/"
    }
}
