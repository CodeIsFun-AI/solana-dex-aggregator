# ADR-002 — Data Storage: Memory for Live Pool Data, PostgreSQL for Saved Lists

| Field                | Value                                       |
|----------------------|---------------------------------------------|
| Status               | Accepted                                    |
| Date                 | 2026-10-27                                  |
| Related requirements | NFR-1, NFR-2, NFR-7, CN-5, CN-11, PD-10     |
| Related tasks        | T-005, T-013                                |

## Context

A quote must take less than 500 ms (NFR-1). Pool data changes every few
seconds and must be at most 10 seconds old (NFR-2). After a restart, the token
search must work with the tokens known before (PD-10). The owner runs
PostgreSQL on the local machine (NFR-7) and approved "live pool data in memory"
(CN-11). Redis and Kafka are used only when needed (CN-5).

## Decision

* **Live pool data** (reserves, prices, tick and bin data) lives only in the
  memory of the service, in one market snapshot that is replaced as a whole
  (`architecture.md` 5.3).
* **PostgreSQL** keeps what must survive a restart: the found pools with their
  fixed data, the tokens (mint, symbol, decimals), and which pools are
  indexed. Flyway manages the database tables, in the schema `dexagg`.
* The database connection is a setting. The default is the owner's local
  PostgreSQL; production sets other values (NFR-7).
* **No Redis and no Kafka** in step 1: one process has nothing to share or
  send to another process.
* **RPC statistics** (F-07) live only in memory: they start from zero after a
  restart, as FR-11 asks.

## Options Considered

| Option                             | For                                   | Against                                               |
|------------------------------------|---------------------------------------|-------------------------------------------------------|
| Memory + PostgreSQL (chosen)       | Fastest quotes; restart keeps lists   | Live data is lost on restart (accepted by PD-10)      |
| Redis for live pool data           | Data shared between several processes | One more server; slower than memory; not needed       |
| Everything in PostgreSQL           | One store                             | Too slow for many updates per second and 500 ms quotes |

## Consequences

* After a restart, quotes say "Data too old" until the first refresh ends
  (PD-10).
* Running two copies of the service would need shared live data. Then Redis
  is the preferred tool (CN-5), with a new ADR.
