// Fake Solana RPC server for tests (architecture.md 4.4, ADR-008). Uses the JDK HTTP server and Jackson, and
// Java-WebSocket for the stream (ADR-010; allowed in this module only, architecture.md 2.2).
plugins {
    application
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    implementation(libs.java.websocket)
}

application {
    mainClass = "dexagg.testsupport.fakerpc.MainKt"
}

// `./gradlew :test-support:fake-rpc:run --args='--port <port> --snapshot <file>'`: a relative snapshot path is
// read from the repository root, where `./gradlew` is run.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
