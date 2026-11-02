import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.ProjectDependency

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.spring) apply false
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.spotless)
}

/**
 * Allowed project dependencies of each module (architecture.md 2.2).
 * Any module may also use `:test-support:fake-rpc`, but only in its tests.
 */
val allowedModuleDependencies: Map<String, Set<String>> =
    mapOf(
        ":core" to emptySet(),
        ":solana-rpc" to emptySet(),
        ":solana-dex" to setOf(":core"),
        ":solana-indexer" to setOf(":core", ":solana-rpc", ":solana-dex"),
        ":jupiter" to setOf(":core"),
        ":app" to setOf(":core", ":solana-rpc", ":solana-dex", ":solana-indexer", ":jupiter"),
        ":test-support:fake-rpc" to emptySet(),
    )
val testOnlyModule = ":test-support:fake-rpc"

/**
 * Problems of one module with the borders of architecture.md 2.2, read from its declared dependencies.
 * Reading the declared dependencies does not resolve them, so this works while the build is configured.
 */
fun moduleDependencyProblems(module: Project): List<String> {
    val modulePath = module.path
    val allowed =
        allowedModuleDependencies[modulePath]
            ?: return listOf("Module '$modulePath' has no row in architecture.md 2.2.")
    val mainDependencies =
        listOf("compileClasspath", "runtimeClasspath")
            .flatMap { module.configurations.getByName(it).allDependencies }
    val testDependencies =
        listOf("testCompileClasspath", "testRuntimeClasspath")
            .flatMap { module.configurations.getByName(it).allDependencies }
    val allowedText = if (allowed.isEmpty()) "nothing" else allowed.sorted().joinToString(", ")
    val problems = mutableListOf<String>()
    mainDependencies.filterIsInstance<ProjectDependency>().map { it.path }.distinct().forEach { used ->
        if (used != modulePath && used !in allowed) {
            val hint = if (used == testOnlyModule) " It may be used only in tests." else ""
            problems +=
                "Module '$modulePath' must not depend on module '$used' (architecture.md 2.2; " +
                "'$modulePath' may use: $allowedText).$hint"
        }
    }
    val mainModules = mainDependencies.filterIsInstance<ProjectDependency>().map { it.path }.toSet()
    testDependencies.filterIsInstance<ProjectDependency>().map { it.path }.distinct().forEach { used ->
        if (used !in mainModules && used != modulePath && used !in allowed && used != testOnlyModule) {
            problems +=
                "Module '$modulePath' must not depend on module '$used' in its tests " +
                "(architecture.md 2.2; '$modulePath' may use: $allowedText, and '$testOnlyModule' in tests)."
        }
    }
    if (modulePath == ":core") {
        mainDependencies
            .filterIsInstance<ExternalModuleDependency>()
            .filterNot { it.group == "org.jetbrains.kotlin" && it.name.startsWith("kotlin-stdlib") }
            .map { "${it.group}:${it.name}" }
            .distinct()
            .forEach { library ->
                problems +=
                    "Module ':core' must not depend on the library '$library' " +
                    "(architecture.md 2.2: 'core' uses only the Kotlin standard library)."
            }
    }
    return problems.toList()
}

val libsCatalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

spotless {
    kotlinGradle {
        target("*.gradle.kts")
        ktlint(libsCatalog.findVersion("ktlint").get().requiredVersion)
    }
}

// Every module is configured; a folder that only groups modules (like `test-support`) is not a module.
configure(subprojects.filter { it.childProjects.isEmpty() }) {
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "com.diffplug.spotless")

    extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
        jvmToolchain(25)
    }

    extensions.configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        val ktlintVersion = libsCatalog.findVersion("ktlint").get().requiredVersion
        kotlin {
            target("src/**/*.kt")
            ktlint(ktlintVersion)
        }
        kotlinGradle {
            target("*.gradle.kts")
            ktlint(ktlintVersion)
        }
    }

    // Shared test setup: one JUnit version in every module, managed by the Spring Boot BOM (ADR-015).
    dependencies {
        "testImplementation"(platform(libsCatalog.findLibrary("spring-boot-bom").get()))
        "testImplementation"(kotlin("test"))
        "testImplementation"(libsCatalog.findLibrary("junit-jupiter").get())
        "testImplementation"(libsCatalog.findLibrary("mockk").get())
        "testRuntimeOnly"(libsCatalog.findLibrary("junit-platform-launcher").get())
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }

    val moduleDependencyProblems = provider { moduleDependencyProblems(project) }

    val checkModuleDependencies =
        tasks.register("checkModuleDependencies") {
            group = "verification"
            description = "Fails when this module uses a module or library that architecture.md 2.2 does not allow."
            val problems = moduleDependencyProblems
            inputs.property("problems", problems)
            doLast {
                val found = problems.get()
                if (found.isNotEmpty()) {
                    throw GradleException(found.joinToString(separator = "\n"))
                }
            }
        }

    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(checkModuleDependencies)
    }
}

// The border check runs when the build is configured, before Gradle builds the task graph, so that a forbidden
// use that makes a cycle with an allowed use is reported by its border and not by Gradle's cycle error
// (architecture.md 2.2, "Border check message"). The `checkModuleDependencies` tasks check the same rules again.
gradle.projectsEvaluated {
    val problems =
        subprojects
            .filter { it.childProjects.isEmpty() }
            .flatMap { moduleDependencyProblems(it) }
    if (problems.isNotEmpty()) {
        throw GradleException(problems.joinToString(separator = "\n"))
    }
}
