// Solana JSON-RPC client (architecture.md 4.1). Uses no project module (architecture.md 2.2).
dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)

    testImplementation(project(":test-support:fake-rpc"))
}
