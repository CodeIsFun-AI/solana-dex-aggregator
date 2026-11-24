plugins {
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(project(":solana-rpc"))
    implementation(project(":solana-dex"))
    implementation(project(":solana-indexer"))
    implementation(project(":jupiter"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.postgresql)
    implementation(libs.kotlin.reflect)
    runtimeOnly(libs.postgresql)

    testImplementation(libs.spring.boot.starter.test)
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.spring.boot.testcontainers)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(project(":test-support:fake-rpc"))
    testImplementation(testFixtures(project(":solana-indexer")))
    // Jupiter is faked with WireMock in the comparison tests; no test calls the real API (technical standards 8).
    testImplementation(libs.wiremock.standalone)
    // ADR-018: Logback on the test classpath only, to check that a comparison writes no log line (CN-12).
    testImplementation(libs.logback.classic)
}

tasks.bootRun {
    jvmArgs("-Xmx4g")
}

// The quote speed test (SOLANADEXA-73) runs on its own, by `./gradlew :app:speedTest`: it is tagged
// `speed`, and the normal `./gradlew build` leaves that tag out.
tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("speed")
    }
}

val speedTest by tasks.registering(Test::class) {
    group = "verification"
    description = "Runs the quote speed test (SOLANADEXA-73, tag speed)."
    dependsOn(tasks.named("testClasses"))
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("speed")
    }
    maxHeapSize = "4g"
    testLogging {
        showStandardStreams = true
    }
}

// Acceptance smoke test (SOLANADEXA-72): starts the three fake providers of the `acceptance` profile, a throwaway
// PostgreSQL, and the service through `main` (the boot jar with the `acceptance` profile), then checks the REST API.
// Run it with `./gradlew :app:acceptanceSmokeTest` (add `-PskipWeb` to skip the web UI build).
val acceptanceSmokeTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Runs the acceptance smoke test (SOLANADEXA-72)."
    dependsOn(tasks.named("testClasses"), tasks.named("bootJar"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("dexagg.app.acceptance.AcceptanceSmokeTestKt")
    workingDir = rootProject.projectDir
}

// Web UI (ADR-006, technical-standards.md 11 and 12): `npm ci` and `npm run build` in `web/`, then
// `web/dist` goes into the static resources of the jar. `-PskipWeb` skips this. `npm` comes from the PATH.
val webDir = rootProject.layout.projectDirectory.dir("web")
val skipWeb = providers.gradleProperty("skipWeb").isPresent
val npmCommand = if (System.getProperty("os.name").startsWith("Windows")) "npm.cmd" else "npm"

val webInstall by tasks.registering(Exec::class) {
    description = "Installs the web UI packages with npm ci."
    workingDir = webDir.asFile
    commandLine(npmCommand, "ci")
    inputs.files(webDir.file("package.json"), webDir.file("package-lock.json"))
    outputs.dir(webDir.dir("node_modules"))
}

val webBuild by tasks.registering(Exec::class) {
    description = "Builds the web UI into web/dist."
    dependsOn(webInstall)
    workingDir = webDir.asFile
    commandLine(npmCommand, "run", "build")
    inputs.dir(webDir.dir("src"))
    inputs.files(
        webDir.file("index.html"),
        webDir.file("package-lock.json"),
        webDir.file("vite.config.ts"),
        webDir.file("tsconfig.json"),
        webDir.file("tsconfig.app.json"),
        webDir.file("tsconfig.node.json"),
    )
    outputs.dir(webDir.dir("dist"))
}

if (!skipWeb) {
    tasks.processResources {
        from(webBuild) {
            into("static")
        }
    }
}
