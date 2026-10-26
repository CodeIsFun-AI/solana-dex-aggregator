# ADR-003 — Chain-Neutral Core for Routing

| Field                | Value                                |
|----------------------|--------------------------------------|
| Status               | Accepted                             |
| Date                 | 2026-10-27                           |
| Related requirements | NFR-3, FR-2, FR-5, FR-6, F-04 AC 11  |
| Related tasks        | T-013, T-014, T-015, T-019           |

## Context

NFR-3: adding a new DEX or a new chain must not need a change in the routing
core. Only Solana is built now (CN-7, FX-9).

## Decision

* The `core` module holds the market model, the token search, and the route
  search. It knows nothing about Solana, RPC, Spring, or any DEX.
* A token is named by a chain name and an address string. A pool is an
  interface: its two tokens, its data time, and a function that gives the
  output for an input amount (`architecture.md` 5.2).
* Each DEX is an adapter in the `solana-dex` module that turns chain accounts
  into core pools. A new DEX is a new adapter. A new chain is a new set of
  modules (RPC, adapters, indexer) that fill the same market store.
* Chain rules that the core needs, such as "does this text look like an
  address", come through a small interface given by the chain module.
* The build checks that `core` depends on no other project module and on no
  framework.

## Options Considered

| Option                                    | For                                   | Against                                      |
|-------------------------------------------|---------------------------------------|----------------------------------------------|
| Chain-neutral core with adapters (chosen) | Meets NFR-3; core tests need no chain | A small amount of extra interface code       |
| Solana types used in the routing code     | Less code now                         | Breaks NFR-3; every new chain changes the core |

## Consequences

* The Reviewer checks NFR-3 by looking at the module dependencies and the
  `core` code (F-04 AC 11).
* Token transfer fees (PD-11) are applied by the Solana adapter inside the
  pool function, so the core needs no Solana rule for them.
