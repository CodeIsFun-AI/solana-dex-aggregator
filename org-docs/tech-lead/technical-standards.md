# Technical Standards — Solana DEX Aggregator

Every section is numbered, so a task can name the sections it needs.

---

## 1. Choices

The reasons are in each ADR. Versions: use the newest stable patch at the
start of the task.

| Area                  | Choice                                                                 | ADR     |
|-----------------------|------------------------------------------------------------------------|---------|
| Shape                 | One Spring Boot service, built from separate Gradle modules            | ADR-001 |
| Backend language      | Kotlin 2.3 or newer, compiled for Java 25 (JDK 25 toolchain)           | ADR-001 |
| Framework             | Spring Boot 4.x, only in the `app` module                              | ADR-001 |
| Build                 | Gradle 9.x with the Gradle wrapper, Kotlin DSL                         | ADR-001 |
| Live pool data        | In the memory of the service                                           | ADR-002 |
| Database              | PostgreSQL (owner's local server; production by settings), Flyway      | ADR-002 |
| Redis, Kafka          | Not used in step 1                                                     | ADR-002 |
| Routing core          | Chain-neutral `core` module                                            | ADR-003 |
| Solana RPC access     | Own JSON-RPC client over HTTP (JDK HTTP client, Jackson), provider pool | ADR-004 |
| Response time numbers | HdrHistogram                                                           | ADR-004 |
| Key math (PDA check)  | BouncyCastle (Ed25519 point check), JDK SHA-256                        | ADR-004 |
| Route search          | Every simple token path, best pool per hop, whole-number math          | ADR-005 |
| Web UI                | React, TypeScript (strict), Vite, served by the backend                | ADR-006 |
| Settings              | Spring configuration; local secrets in git-ignored `application-test.yml` | ADR-007 |
| Tests                 | JUnit 5, kotlin.test, MockK, Testcontainers, WireMock, Vitest, Playwright | ADR-008 |

---

## 2. Machine Prerequisites

The human set these up on 2026-10-27, and approved the commands for the
Developer.

| Tool or access                                   | Version or detail                                          | Permission                         |
|--------------------------------------------------|------------------------------------------------------------|------------------------------------|
| JDK                                              | Java 25 (for example Eclipse Temurin 25), `JAVA_HOME` set  | Command `java`                     |
| Gradle                                           | Through the wrapper `./gradlew` (downloads Gradle 9.x)     | Command `./gradlew`                |
| Node.js and npm                                  | Node.js 24 LTS                                             | Command `npm`                      |
| Docker Engine                                    | Usable without `sudo`; only for Testcontainers in tests    | No direct `docker` command needed  |
| Git                                              | Local repository only, no push                             | Command `git`                      |
| curl                                             | For research tasks                                         | Command `curl`                     |
| PostgreSQL                                       | Owner's server on `localhost:5432`, user `postgres`        | Used only by the running service   |
| RPC providers and Jupiter key                    | In `application-test.yml`, filled by the owner (section 7) | —                                  |
| Network                                          | Maven Central, npm registry, RPC providers, DEX web APIs, Jupiter API | —                       |

---

## 3. Repository Layout

```text
settings.gradle.kts, build.gradle.kts, gradle/      the Gradle build
app/                    Spring Boot application, HTTP API, settings, wiring
core/                   chain-neutral market model, token search, route search
solana-rpc/             Solana JSON-RPC client, provider pool, statistics
solana-dex/             Solana keys, token data, DEX adapters (one package per DEX)
solana-indexer/         pool discovery, prices, refresh, saved lists (added after research)
jupiter/                Jupiter quote client (added after research)
test-support/fake-rpc/  fake Solana RPC server for tests
web/                    React web UI (npm project)
acceptance-tests/       QA acceptance tests (section 10)
```

* The allowed dependencies between modules are in `architecture.md` 2.
* Root Kotlin package: `dexagg`, then the module name. Example:
  `dexagg.core.routing`, `dexagg.solana.dex.raydium.clmm`.

---

## 4. Kotlin Code Rules

* Follow the official Kotlin coding conventions. The build runs ktlint (through
  the Gradle Spotless plugin) and fails on a rule break.
* Names: classes in `PascalCase`, functions and values in `camelCase`,
  constants in `UPPER_SNAKE_CASE`. Names say what a thing is: `poolAddress`,
  not `pa`.
* Prefer immutable data: `val`, data classes, read-only collections. Objects
  shared between threads must be immutable or safe for many threads.
* Threads: blocking code on virtual threads (Spring
  `spring.threads.virtual.enabled=true`). No Kotlin coroutines in step 1.
* No floating point (`Double`, `Float`) in swap math or token amounts. Use
  `BigInteger`, or `Long` with checked math. USD values may use `BigDecimal`.
* Only `app` uses Spring annotations. Other modules give plain classes with
  constructors; `app` creates them.
* Public classes and functions of a module that other modules use get a short
  KDoc comment that says what they do.

---

## 5. Errors

* Expected outcomes are values, not exceptions. Example: a route search
  returns a result type with one case per outcome (`architecture.md` 5.7).
* Exceptions are for real failures: a provider does not answer, data cannot be
  decoded, a bug.
* Each module has its own exception types with a clear message. Never throw a
  bare `RuntimeException` or `Exception`.
* Never swallow an exception silently. Either handle it (and log at the right
  level) or let it go up.
* The HTTP API turns outcomes into the error format in `architecture.md` 8.1.
  A stack trace is never sent to a client.

---

## 6. Logging

* Use SLF4J. Each class gets its own logger.
* Levels: `ERROR` for a failure that needs a person; `WARN` for a failure the
  service handles (for example a provider failover); `INFO` for start, stop,
  and state changes (provider down or up again, indexed pool count); `DEBUG`
  for details.
* **Never log a provider URL, an API key, or a password.** Log the provider
  name from the settings instead.
* Do not log once per quote or once per RPC call at `INFO`.

---

## 7. Settings

* All settings are listed in `architecture.md` 3. Add no setting that is not
  there without asking the Tech Lead.
* Bind settings with Spring `@ConfigurationProperties` classes in `app`, and
  check them at start (`architecture.md` 3.2).
* `app/src/main/resources/application.yaml`: defaults, no secret.
* `app/src/main/resources/application-test.yml`: the owner's local values and
  secrets, active with the Spring profile `test`. It is in `.gitignore` and is
  never committed. The owner fills it in.
* `app/src/main/resources/application-test.example.yml`: committed copy of the
  form, with every key and no secret.
* The owner starts the service locally with
  `./gradlew :app:bootRun --args='--spring.profiles.active=test'`, or
  `java -jar app.jar --spring.profiles.active=test`.
* Automated tests never use the profile `test`, and never read
  `application-test.yml`.

---

## 8. Testing Rules

* Every task adds tests for its main flow and its error cases (X-4). Each
  product acceptance criterion named in a task has at least one test that
  names it in the test name or a comment, for example `F-04 AC 3`.
* Unit tests sit next to the code in `src/test/kotlin` of the same module.
* Integration tests that start Spring, a database, or the fake RPC server are
  in the same `src/test/kotlin`, in a package or class name ending in
  `IntegrationTest`.
* Database tests use Testcontainers with `postgres:18`. They never use the
  owner's database.
* No test calls Solana mainnet, a real RPC provider, a DEX web API, or the real
  Jupiter API. Use the fake RPC server (`architecture.md` 4.4) or WireMock.
* Tests must not depend on the wall clock where it matters. Code that needs
  the time takes a `java.time.Clock`, and tests give a fixed or moved clock.
* No test sleeps for a fixed time to wait for something. Use a moved clock, or
  wait with a time limit for a condition.
* `./gradlew build` runs every backend test. `npm test` in `web/` runs every
  UI test. Both must pass before a task goes to review.
* Test fixtures (account data, swap vectors) live in `src/test/resources`. A
  fixture file says where its data came from.

---

## 9. Git

* Main branch: `main`.
* A task branch is made from `main` and named `task/<task ID>-short-name`,
  with the ID from the task store, for example
  `task/SOLANADEXA-35-core-market-model`.
* A research branch is named `research/<task ID>-short-name`. It is **never**
  merged. Its code is thrown away.
* Commit messages start with the task ID: `SOLANADEXA-35: add market snapshot`.
* After the Reviewer and QA pass a task, the Developer merges the task branch
  into `main` with `git merge --no-ff`, then deletes the task branch.
* `.gitignore` lists at least: build output, `node_modules/`, `web/dist/`,
  IDE files, and `app/src/main/resources/application-test.yml`.
* No push to GitHub is part of the workflow.

---

## 10. Acceptance Tests (QA)

* QA's acceptance tests live in `acceptance-tests/`, an npm project with
  Playwright and TypeScript. They test the REST API and the web UI from the
  outside.
* They never use mainnet. They start the product against fake RPC servers:
  * Start fake providers: one per provider, with
    `./gradlew :test-support:fake-rpc:run --args='--port <port> --snapshot <file>'`
    (`architecture.md` 4.4). QA stops, slows, and starts a provider through its
    admin endpoints.
  * Start the service with the Spring profile `acceptance`:
    `./gradlew :app:bootRun --args='--spring.profiles.active=acceptance'`. The
    file `app/src/main/resources/application-acceptance.yaml` points the
    providers to the fake servers and the database to a throwaway database.
    This file and the account snapshots in `acceptance-tests/fixtures/` are
    made by the indexing tasks that come after research SOLANADEXA-1 and
    SOLANADEXA-2.
* The service listens on `http://localhost:8080`. The web UI is on the same
  address.

---

## 11. Build Commands

| What                               | Command                                                         |
|------------------------------------|-----------------------------------------------------------------|
| Build and test the backend         | `./gradlew build`                                               |
| Build without the web UI           | `./gradlew build -PskipWeb`                                     |
| Start the service locally          | `./gradlew :app:bootRun --args='--spring.profiles.active=test'` |
| Build the jar (with the web UI)    | `./gradlew :app:bootJar`                                        |
| Install web UI packages            | `npm ci` in `web/`                                              |
| Test the web UI                    | `npm test` in `web/`                                            |
| Start the web UI dev server        | `npm run dev` in `web/` (sends `/api` to `localhost:8080`)      |

---

## 12. Web UI Rules

* TypeScript `strict` mode. ESLint with the React rules; `npm run lint` must
  pass.
* Function components and hooks. No state library: React state is enough for
  step 1.
* All API calls go through one module, `web/src/api/`, with typed requests and
  answers that match `architecture.md` 8.
* Amounts: never use JavaScript numbers for token amounts. Turn token units
  into the smallest unit and back with string or `BigInt` math (PD-4).
* Error messages come from the API `message` field. The UI shows its own
  message only for checks it makes before calling the API (`architecture.md`
  9.3).
* Each page has tests with React Testing Library, with the API faked.

---

## 13. Amounts and JSON

* On the chain, an amount is a whole number of the smallest unit, from 0 to
  18,446,744,073,709,551,615 (the largest 64-bit unsigned number).
* In the REST API, every amount is a JSON **string** of digits, in the smallest
  unit (PD-14). Example: 1.5 SOL is `"1500000000"`.
* Times in the API: durations in whole milliseconds (`dataAgeMs`); points in
  time in ISO-8601 UTC text.
* JSON field names are `camelCase`.
