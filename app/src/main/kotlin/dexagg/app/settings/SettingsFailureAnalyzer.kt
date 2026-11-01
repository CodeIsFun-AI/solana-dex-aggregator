package dexagg.app.settings

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer
import org.springframework.boot.diagnostics.FailureAnalysis
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order

/** Turns a [SettingsException] into a short start failure message that names the setting. */
@Order(Ordered.HIGHEST_PRECEDENCE)
class SettingsFailureAnalyzer : AbstractFailureAnalyzer<SettingsException>() {
    override fun analyze(
        rootFailure: Throwable,
        cause: SettingsException,
    ): FailureAnalysis =
        FailureAnalysis(
            "A setting is not valid. ${cause.message}",
            "Fix the setting ${cause.key} in the settings file or in its environment variable, then start again.",
            cause,
        )
}
