// Pool registry, discovery, prices, refresh, and the IndexStore contract (architecture.md 7). No Spring (architecture.md 2.1).
// Test fixtures: the in-memory IndexStore for the tests of this module and of other modules.
plugins {
    `java-test-fixtures`
}

dependencies {
    // `api`: the IndexStore data types use Pubkey (solana-dex).
    api(project(":core"))
    api(project(":solana-rpc"))
    api(project(":solana-dex"))
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.slf4j.api)

    testImplementation(project(":test-support:fake-rpc"))
    testImplementation(testFixtures(project(":core")))
    // ADR-018: Logback on the test classpath only, so the saver's log lines can be checked.
    testImplementation(libs.logback.classic)
}

// SOLANADEXA-65: the memory test puts 1.5 million pools in the registry and measures the heap.
tasks.withType<Test>().configureEach {
    maxHeapSize = "1g"
}
