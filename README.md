# solana-dex-aggregator
I want to implement a Solana DEX aggregator. I want to copy Jupiter most important Dexes. in the first MVP I don't need the contracts. I only need indexing pools and aggregating the transactions. in the next step I need to implement contracts on test net. My preferences for backend are Kotlin, Java 25, Postgresql, Elasticsearch, Redis, Kafka if th…

## Build and Start

Needs Java 25 (`JAVA_HOME` set) and, for the tests, a Docker Engine (the
database tests use Testcontainers with `postgres:18`). Gradle comes through
the wrapper.

| What                       | Command                                                                 |
|----------------------------|-------------------------------------------------------------------------|
| Build and test the backend | `./gradlew build`                                                       |
| Start the service locally  | `./gradlew :app:bootRun --args='--spring.profiles.active=test'` (runs with `-Xmx4g`) |
| Build the jar              | `./gradlew :app:bootJar`                                                |
| Start the jar              | `java -Xmx4g -jar app/build/libs/app.jar --spring.profiles.active=test` |

The service connects to PostgreSQL (default `jdbc:postgresql://localhost:5432/postgres`,
user `postgres`), creates the schema `dexagg` at start, and listens on
`http://localhost:8080`.
