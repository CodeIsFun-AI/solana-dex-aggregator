// Solana JSON-RPC client (architecture.md 4.1), provider pool (4.2), and provider statistics (4.3). Uses no project module (architecture.md 2.2).
dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    implementation(libs.hdrhistogram)
    implementation(libs.slf4j.api)

    testImplementation(project(":test-support:fake-rpc"))
    // ADR-018: Logback on the test classpath only, so tests can check log lines.
    testImplementation(libs.logback.classic)
}

// SOLANADEXA-58: the scan test reads 200,000 accounts; a small heap proves that no full list or body is built.
tasks.withType<Test>().configureEach {
    maxHeapSize = "256m"
}
