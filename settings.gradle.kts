pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "solana-dex-aggregator"

include(
    "core",
    "solana-rpc",
    "solana-dex",
    "solana-indexer",
    "jupiter",
    "app",
    "test-support:fake-rpc",
)
