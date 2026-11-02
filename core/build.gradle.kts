// Build settings are shared in the root build.gradle.kts.
// Test fixtures: the test helper pools of `core`, for the tests of other modules
// (`testImplementation(testFixtures(project(":core")))`).
plugins {
    `java-test-fixtures`
}
