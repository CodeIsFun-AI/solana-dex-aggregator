# ADR-004 — Solana RPC Access and Provider Failover

| Field                | Value                                         |
|----------------------|-----------------------------------------------|
| Status               | Accepted                                      |
| Date                 | 2026-10-27                                    |
| Related requirements | FR-10, FR-11, NFR-5, NFR-6, PD-6, PD-16       |
| Related tasks        | T-008, T-009, T-010, T-011                    |

## Context

The service reads Solana mainnet data from several free RPC providers, with a
paid backup (FR-10). The paid backup gets no requests while the free providers
work (F-01 AC 2). A failed provider is used again when it works (PD-6). Each
provider has statistics (FR-11).

The service needs only a few read methods: `getSlot`, `getEpochInfo`,
`getAccountInfo`, `getMultipleAccounts`, `getProgramAccounts`.

## Decision

* **Own small client** in the `solana-rpc` module: JSON-RPC over HTTP with the
  JDK HTTP client and Jackson. One call is one HTTP request. No Solana SDK.
* **Provider pool** in front of the clients, with the same methods. Callers
  never see providers. The rules are in `architecture.md` 4.2:
  * free providers are used in turn (round robin), to spread the load over
    their rate limits;
  * a failed call is tried on the next provider; the paid backup is tried only
    when no free provider works;
  * a failed provider is checked again with `getSlot`, and used again when it
    answers.
* **Statistics** are collected by the pool for every call (`architecture.md`
  4.3), in memory.
* WebSocket subscriptions are not used now. Research T-002 may change this with
  a new ADR.

## Options Considered

| Option                                   | For                                       | Against                                                    |
|------------------------------------------|-------------------------------------------|------------------------------------------------------------|
| Own small HTTP client (chosen)           | Few methods; full control of timing and errors for failover and statistics | We write and test the JSON mapping ourselves |
| sol4k (Kotlin Solana library)            | Ready-made types                          | Small project; no control of timing hooks; extra risk      |
| solanaj (Java Solana library)            | Ready-made types                          | Old style; same control problems                           |
| Free providers only as a list in order   | Simpler                                   | The first provider gets all the load and hits its rate limit |

## Consequences

* Failover and statistics are easy to test with the fake RPC server
  (`architecture.md` 4.4).
* If research shows that polling cannot keep data fresh, subscriptions are
  added in the same module, behind the same pool.
