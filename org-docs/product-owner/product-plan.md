# Product Plan — Solana DEX Aggregator

Source: `project-manager/requirements.md` (confirmed 2026-10-26). This plan
refers to requirements by ID and does not copy them. Product decisions are in
`product-decisions.md`. Each step 1 feature has its own file in `features/`.

---

## 1. Goals

| ID  | Goal                                                                                       | Serves     |
|-----|--------------------------------------------------------------------------------------------|------------|
| G-1 | The owner gets correct best-route quotes over the main Jupiter DEX sources.                 | BR-1       |
| G-2 | The product grows in three steps: quotes, then real swaps on devnet, then split routes.     | BR-2       |
| G-3 | The owner can use and learn from the product as an internal tool.                          | BR-3       |
| G-4 | The owner can see how our quotes compare with Jupiter's quotes.                            | BR-4       |

---

## 2. Scope

### In Scope

| Step | What                                                                 | Requirements                                   |
|------|----------------------------------------------------------------------|------------------------------------------------|
| 1    | Pool indexing, best-route quotes, quote API and web UI, Jupiter comparison, RPC failover and statistics | FR-1, FR-2, FR-4 to FR-11, FR-17, NFR-1 to NFR-7 |
| 2    | Our router on devnet, devnet test pools, swap transaction, wallet swap in the web UI, slippage | FR-3, FR-13, FR-14, FR-15, FR-18, NFR-4  |
| 3    | Split routes in the quote engine and in our router                   | FR-16                                          |

### Out of Scope

FX-1 to FX-8, FX-10, FX-12, FX-13, FX-15, FX-16. FR-12 is removed (FX-14).

### Future Scope

| Item                                  | Source |
|---------------------------------------|--------|
| Analysis of past swaps, step 4 or later | FX-11  |
| Other chains, such as EVM chains      | FX-9   |
| A rate limit on the API               | FX-14  |
| A public product                      | BR-3   |

These items are not planned. They need new requirements first.

---

## 3. Epics

| ID   | Epic                    | Goal                                                                     | Business value                                                | Features         | Step | Depends on |
|------|-------------------------|--------------------------------------------------------------------------|---------------------------------------------------------------|------------------|------|------------|
| E-1  | Chain Data Access       | The service always has a working source of chain data, and the owner sees how each source behaves. | Without chain data there are no pools and no quotes.          | F-01, F-07       | 1    | —          |
| E-2  | Pool Indexing           | The service knows the current state of every pool that matters.          | Quotes are only as good as the pool data.                     | F-02             | 1    | E-1        |
| E-3  | Quotes                  | A user gets the best route and output amount for a swap.                 | This is the main product promise (G-1).                       | F-03, F-04       | 1    | E-2        |
| E-4  | Quote Web UI            | The owner gets quotes without writing API calls.                         | The easiest way for the owner to use the product (G-3).       | F-05             | 1    | E-3        |
| E-5  | Quote Check with Jupiter | The owner compares our quotes with Jupiter's.                           | The owner can trust, or question, our quotes (G-4).           | F-06             | 1    | E-3        |
| E-6  | Devnet Swaps            | A user runs a real multi-hop swap through our router on devnet.          | Turns quotes into swaps (G-2).                                | F-08 to F-11     | 2    | E-3, E-4   |
| E-7  | Split Routes            | One swap can be split over several routes.                               | Better output for large swaps (G-1, G-2).                     | F-12, F-13       | 3    | E-6        |

---

## 4. Delivery Order

```text
Step 1   1a  F-01 RPC failover, F-02 pool indexing
         1b  F-03 token selection, F-04 best-route quote
         1c  F-05 quote web UI, F-06 Jupiter comparison
         1d  F-07 RPC statistics (may start any time after F-01)
            |
Step 2   F-08 devnet test pools, F-09 router program,
         F-10 swap transaction, F-11 wallet swap in the web UI
            |
Step 3   F-12 split route quotes, F-13 split routes in the router
```

Why this order:

* **1a first:** pools need chain data, and every quote needs pools.
* **1b next:** the quote is the main product promise. The user needs tokens to
  ask for a quote.
* **1c next:** the web UI and the comparison both show quotes, so they come
  after the quote. The comparison is how the owner accepts step 1 (BR-4).
* **1d:** statistics help the owner, but quotes work without them.
* **Step 2 after step 1:** a swap runs a route that the quote engine found
  (BR-2).
* **Step 3 after step 2:** split routes must work in our router too (FR-16).

**Acceptance of step 1:** every acceptance criterion of F-01 to F-07 passes, and
the owner has used F-06 to check quotes for pairs of their choice (BR-4).

**Acceptance of step 2:** as written in `requirements.md`, section 3.

---

## 5. Rules for Every Feature

These requirements apply to every feature. They are not repeated in each
feature file.

| Rule | Requirement | How it is checked                                                            |
|------|-------------|------------------------------------------------------------------------------|
| X-1  | NFR-7       | The whole system of each step runs locally: one backend process (Gradle or jar) and the web UI, using the PostgreSQL on the machine. Every setting, also the database connection, can be changed for production. No Docker Compose file. |
| X-2  | NFR-5       | The owner changes limits in settings, with no code change (PD-9).            |
| X-3  | NFR-4       | No private key is stored on the server, in any step.                         |
| X-4  | —           | Each feature has automated tests for its main flow and its error cases, and they pass. |

---

## 6. Risks

The Tech Lead checks these assumptions (backlog item R-01).

| Assumption | Affects             | If it is false                                                       |
|------------|---------------------|----------------------------------------------------------------------|
| AS-1       | Step 2 (F-08, F-09) | Step 2 needs another way to test the router. The owner decides again. |
| AS-2       | F-01, F-02, F-04    | Data may be older than the NFR-2 limit. The owner must choose a bigger paid plan. |
| AS-3       | F-06                | F-06 needs another source to compare with. The owner decides again.  |

---

## 7. Backlog

Priority is inside the step. High: the step does not work without it. Medium:
the step works without it, but it is still part of the step.

| Item | Type     | Epic | Title                                  | Requirements | Feature file                          | Step | Priority | Depends on       | Status                 |
|------|----------|------|----------------------------------------|--------------|---------------------------------------|------|----------|------------------|------------------------|
| R-01 | Research | —    | Check assumptions AS-1, AS-2, AS-3     | AS-1 to AS-3 | —                                     | 1    | High     | —                | Ready (Tech Lead)      |
| F-01 | Feature  | E-1  | RPC provider failover                  | FR-10        | `features/F-01-rpc-failover.md`       | 1    | High     | —                | Ready                  |
| F-02 | Feature  | E-2  | Pool indexing                          | FR-1, FR-4   | `features/F-02-pool-indexing.md`      | 1    | High     | F-01             | Ready                  |
| F-03 | Feature  | E-3  | Token selection                        | FR-17        | `features/F-03-token-selection.md`    | 1    | High     | F-02             | Ready                  |
| F-04 | Feature  | E-3  | Best-route quote in the REST API       | FR-2 to FR-7 | `features/F-04-best-route-quote.md`   | 1    | High     | F-02, F-03       | Ready                  |
| F-05 | Feature  | E-4  | Quote web UI                           | FR-8         | `features/F-05-quote-web-ui.md`       | 1    | High     | F-03, F-04       | Ready                  |
| F-06 | Feature  | E-5  | Jupiter comparison                     | FR-9         | `features/F-06-jupiter-comparison.md` | 1    | High     | F-04, F-05, R-01 | Ready                  |
| F-07 | Feature  | E-1  | RPC provider statistics                | FR-11        | `features/F-07-rpc-statistics.md`     | 1    | Medium   | F-01, F-05       | Ready                  |
| F-08 | Feature  | E-6  | Devnet test pools and their indexing   | FR-13        | —                                     | 2    | High     | Step 1, R-01     | Not defined yet (PD-1) |
| F-09 | Feature  | E-6  | Router program with minimum output     | FR-3         | —                                     | 2    | High     | F-08             | Not defined yet (PD-1) |
| F-10 | Feature  | E-6  | Unsigned swap transaction, slippage    | FR-14, FR-18 | —                                     | 2    | High     | F-09             | Not defined yet (PD-1) |
| F-11 | Feature  | E-6  | Wallet swap in the web UI              | FR-15, FR-18 | —                                     | 2    | High     | F-10             | Not defined yet (PD-1) |
| F-12 | Feature  | E-7  | Split route quotes on mainnet data     | FR-16        | —                                     | 3    | High     | Step 2           | Not defined yet (PD-1) |
| F-13 | Feature  | E-7  | Split routes in our router on devnet   | FR-16        | —                                     | 3    | High     | F-12             | Not defined yet (PD-1) |

Why each step 1 priority:

* **F-01, F-02:** without chain data and pools there is no quote.
* **F-03, F-04:** the quote is the main product promise (G-1).
* **F-05:** the owner's main way to use the product (G-3).
* **F-06:** the owner accepts step 1 with it (BR-4).
* **F-07:** helps the owner watch the providers. Quotes work without it.
* **R-01:** if an assumption is false, the plan changes. The sooner we know,
  the less work is lost.
