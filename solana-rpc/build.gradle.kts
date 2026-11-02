// Solana JSON-RPC client (architecture.md 4.1) and provider statistics (4.3). Uses no project module (architecture.md 2.2).
dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    implementation(libs.hdrhistogram)

    testImplementation(project(":test-support:fake-rpc"))
}
