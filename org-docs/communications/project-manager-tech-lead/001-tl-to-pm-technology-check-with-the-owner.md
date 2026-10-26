# 001 — Tech Lead → Project Manager: Technology Check With the Owner

| Field       | Value                                                                                                   |
|-------------|---------------------------------------------------------------------------------------------------------|
| Type        | Request                                                                                                 |
| From        | Tech Lead                                                                                               |
| To          | Project Manager                                                                                         |
| Date        | 2026-10-26                                                                                              |
| Project     | solana-dex-aggregator                                                                                   |
| Follows     | —                                                                                                       |
| Inputs read | `00-brief.md`, `requirements.md`, `open-questions.md`, `product-plan.md`, `product-decisions.md`, F-01 to F-07 |
| Blocks      | Technology choices, architecture, and all step 1 tasks                                                  |

## Why This Request Exists

The brief says "check the technologies with me". CN-5 can be read as "Redis must be used". Also, Solana on-chain programs (step 2) cannot be written in Kotlin or Java. The owner must confirm these choices before I plan.

---

## TL-Q1 — Step 1 technology list

**About:** brief ("check the technologies with me"), CN-4, CN-5, NFR-1, NFR-7, FR-8
**Why the asking role cannot answer:** the owner asked to check the technologies personally.
**Affects:** every step 1 task.
**Proposed answer:** the owner accepts this list for step 1:

| Area               | Choice                                                         | Short reason                                                         |
|--------------------|----------------------------------------------------------------|----------------------------------------------------------------------|
| Backend language   | Kotlin, running on Java 25                                     | CN-4.                                                                |
| Backend framework  | Spring Boot 4, built with Gradle                               | Well known, supports Kotlin and Java 25.                             |
| Shape              | One backend service with clear inner parts                     | Simplest design that meets the requirements.                        |
| Database           | PostgreSQL                                                     | Keeps the list of found pools and token data after a restart.        |
| Live pool data     | In the memory of the backend service                          | Fastest way to find routes in under 500 ms (NFR-1).                 |
| Redis              | Not used in step 1                                             | One service only, so there is nothing to share between services.    |
| Kafka              | Not used in step 1                                             | One service only, so no messages between services are needed.       |
| Elasticsearch      | Not used (FX-13)                                               | No full-text search.                                                 |
| Web UI             | React with TypeScript                                          | The step 2 wallet tools (for example Phantom) are made for this.    |
| Local run          | Docker Compose (NFR-7)                                         | Required.                                                            |

---

## TL-Q2 — Redis is "if needed", not required

**About:** CN-5, brief
**Why the asking role cannot answer:** CN-5 is a constraint. Only the owner can change it.
**Affects:** technology choices, architecture.
**Proposed answer:** Redis is used only if needed, like Kafka. It is not used in step 1. CN-5 becomes: "PostgreSQL. Redis and Kafka only if needed. No Elasticsearch in step 1." It can be added later, for example if the service is split in several copies.

---

## TL-Q3 — Language of the step 2 router program

**About:** CN-2, CN-4, FR-3
**Why the asking role cannot answer:** CN-4 names the backend languages. Only the owner can say if it covers on-chain programs.
**Affects:** step 2 architecture. Step 1 must not block it.
**Proposed answer:** CN-4 is for the backend only. The step 2 router program on devnet is written in Rust with the Anchor framework, because Solana programs run Rust (not Kotlin or Java). The backend stays Kotlin and Java 25.
