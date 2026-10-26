# ADR-001 — One Service With Separate Gradle Modules

| Field                | Value                          |
|----------------------|--------------------------------|
| Status               | Accepted                       |
| Date                 | 2026-10-27                     |
| Related requirements | CN-4, CN-10, CN-11, NFR-3, NFR-7 |
| Related tasks        | T-005                          |

## Context

The owner wants one backend service with a modular design (CN-10), in Kotlin on
Java 25 with Spring Boot 4 and Gradle (CN-4, CN-11). NFR-3 asks that a new DEX
or a new chain needs no change in the routing core. NFR-7 says the system runs
locally as one backend process.

## Decision

* One Spring Boot application, started as one process.
* The code is split into Gradle modules. Each module has one job. The modules
  and the allowed dependencies between them are in `architecture.md` section 2.
* Only the `app` module uses Spring. The other modules are plain Kotlin, and
  `app` wires them together. This keeps the borders easy to see and to test.
* The build fails when a module uses a module it may not use (a check in the
  Gradle build).

## Options Considered

| Option                                   | For                                        | Against                                                        |
|------------------------------------------|--------------------------------------------|----------------------------------------------------------------|
| One service, Gradle modules (chosen)     | Simple to run; borders checked by the build | Modules can only be split into services later with some work   |
| One service, one module with packages    | Simplest build                             | Borders are not checked; against CN-10                          |
| Several services (indexer, quote API)    | Each can scale alone                       | Needs a message queue or shared store; not needed for step 1    |

## Consequences

* Easy to start, test, and debug: one process.
* Live pool data can stay in memory (ADR-002).
* If the service must be split later, the module borders show where. Then
  Kafka or Redis may become needed (CN-5).
