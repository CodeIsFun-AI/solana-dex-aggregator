# ADR-008 — Testing Tools

| Field                | Value                                     |
|----------------------|-------------------------------------------|
| Status               | Accepted                                  |
| Date                 | 2026-10-27                                |
| Related requirements | X-4, NFR-7, F-01 AC 7, F-07 AC 8          |
| Related tasks        | T-005, T-009                              |

## Context

Every feature needs automated tests (X-4). Tests must never use the owner's
own database (NFR-7 details). Failover tests need RPC providers that we can
stop and start. Tests must not depend on Solana mainnet, which changes every
second.

## Decision

| Need                        | Tool                                                                 |
|-----------------------------|----------------------------------------------------------------------|
| Kotlin unit tests           | JUnit 5 with `kotlin.test` assertions, MockK for test doubles         |
| Database tests              | Testcontainers with the `postgres:18` image (needs Docker)            |
| Solana RPC in tests         | Our fake RPC server, module `test-support:fake-rpc` (`architecture.md` 4.4) |
| Other outside HTTP APIs     | WireMock                                                             |
| Spring web layer tests      | Spring Boot test support with MockMvc                                |
| Web UI tests                | Vitest with React Testing Library; API calls faked                   |
| Acceptance tests (QA)       | Playwright with TypeScript, in `acceptance-tests/`                   |

No automated test calls Solana mainnet, a real RPC provider, or the real
Jupiter API.

## Options Considered

| Option                                 | For                               | Against                                       |
|----------------------------------------|-----------------------------------|-----------------------------------------------|
| Testcontainers PostgreSQL (chosen)     | Same database as production; throwaway | Needs Docker                              |
| Owner's local PostgreSQL in tests      | No Docker                         | Forbidden: tests must not touch the owner's data |
| H2 in-memory database                  | Fast                              | Not the same SQL as PostgreSQL                |
| WireMock as fake RPC                   | Ready-made                        | Hard to answer `getMultipleAccounts` for any list of keys |

## Consequences

* Docker must work without `sudo` on the Developer's machine (asked and done).
* The fake RPC server is also used by QA to stop and start providers from
  outside.
