// Fake Solana RPC server for tests (architecture.md 4.4, ADR-008). Uses only the JDK HTTP server and Jackson.
plugins {
    application
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
}

application {
    mainClass = "dexagg.testsupport.fakerpc.MainKt"
}

// `./gradlew :test-support:fake-rpc:run --args='--port <port> --snapshot <file>'`: a relative snapshot path is
// read from the repository root, where `./gradlew` is run.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
