// Jupiter quote client (`/swap/v2/build`) and the route checks (architecture.md 8.5.1, ADR-013). May use `core` only (2.2).
dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    implementation(libs.slf4j.api)

    testImplementation(libs.wiremock.standalone)
    // ADR-018: Logback on the test classpath only, to check log lines.
    testImplementation(libs.logback.classic)
}
