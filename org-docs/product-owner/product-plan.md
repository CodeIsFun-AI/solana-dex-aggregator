# Product Plan — Solana DEX Aggregator

Source: `project-manager/requirements.md` (confirmed 2026-10-26). This plan
refers to requirements by ID and does not copy them. Product decisions are in
`product-decisions.md`. Epics and features are items of the task store; list
them with `list_tasks`. The old IDs (E-1, F-01, ...) map to the new ones in
PD-18.

---

## 1. Goals

| ID  | Goal                                                                                    | Serves |
|-----|-----------------------------------------------------------------------------------------|--------|
| G-1 | The owner gets correct best-route quotes over the main Jupiter DEX sources.             | BR-1   |
| G-2 | The product grows in three steps: quotes, then real swaps on devnet, then split routes. | BR-2   |
| G-3 | The owner can use and learn from the product as an internal tool.                       | BR-3   |
| G-4 | The owner can see how our quotes compare with Jupiter's quotes.                         | BR-4   |

---

## 2. Scope

### In Scope

| Step | What                                                                                                    | Requirements                                     |
|------|---------------------------------------------------------------------------------------------------------|--------------------------------------------------|
| 1    | Pool indexing, best-route quotes, quote API and web UI, Jupiter comparison, RPC failover and statistics | FR-1, FR-2, FR-4 to FR-11, FR-17, NFR-1 to NFR-7 |
| 2    | Our router on devnet, devnet test pools, swap transaction, wallet swap in the web UI, slippage          | FR-3, FR-13, FR-14, FR-15, FR-18, NFR-4          |
| 3    | Split routes in the quote engine and in our router                                                      | FR-16                                            |

### Out of Scope

FX-1 to FX-8, FX-10, FX-12, FX-13, FX-15, FX-16. FR-12 is removed (FX-14).

### Future Scope

| Item                                    | Source |
|-----------------------------------------|--------|
| Analysis of past swaps, step 4 or later | FX-11  |
| Other chains, such as EVM chains        | FX-9   |
| A rate limit on the API                 | FX-14  |
| A public product                        | BR-3   |

These items are not planned. They need new requirements first.

---

## 3. Delivery Order

| Stage | Epics                                                            | Features                                                              |
|-------|------------------------------------------------------------------|-----------------------------------------------------------------------|
| 1a    | SOLANADEXA-3 Chain Data Access, SOLANADEXA-4 Pool Indexing       | SOLANADEXA-10 RPC failover, SOLANADEXA-11 pool indexing               |
| 1b    | SOLANADEXA-5 Quotes                                              | SOLANADEXA-12 token selection, SOLANADEXA-13 best-route quote         |
| 1c    | SOLANADEXA-6 Quote Web UI, SOLANADEXA-7 Quote Check with Jupiter | SOLANADEXA-14 quote web UI, SOLANADEXA-15 Jupiter comparison          |
| 1d    | SOLANADEXA-3 Chain Data Access                                   | SOLANADEXA-16 RPC statistics (may start any time after SOLANADEXA-10) |
| 2     | SOLANADEXA-8 Devnet Swaps                                        | SOLANADEXA-17 to SOLANADEXA-20 (not defined yet, PD-1)                |
| 3     | SOLANADEXA-9 Split Routes                                        | SOLANADEXA-21, SOLANADEXA-22 (not defined yet, PD-1)                  |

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

Priority is inside the step. High: the step does not work without it.
Medium: the step works without it, but it is still part of the step. Each
feature states the reason for its priority.

**Acceptance of step 1:** every acceptance criterion of SOLANADEXA-10 to
SOLANADEXA-16 passes, and the owner has used SOLANADEXA-15 to check quotes for
pairs of their choice (BR-4).

**Acceptance of step 2:** as written in `requirements.md`, section 3.

---

## 4. Rules for Every Feature

These requirements apply to every feature. They are not repeated in each
feature.

| Rule | Requirement | How it is checked                                                                       |
|------|-------------|-----------------------------------------------------------------------------------------|
| X-1  | NFR-7       | The whole system of each step runs locally: one backend process (Gradle or jar) and the web UI, using the PostgreSQL on the machine. Every setting, also the database connection, can be changed for production. No Docker Compose file. |
| X-2  | NFR-5       | The owner changes limits in settings, with no code change (PD-9).                       |
| X-3  | NFR-4       | No private key is stored on the server, in any step.                                    |
| X-4  | —           | Each feature has automated tests for its main flow and its error cases, and they pass. |

---

## 5. Risks

The Tech Lead checks these assumptions. Its research tasks are in the task
store (SOLANADEXA-1, SOLANADEXA-2 for AS-2).

| Assumption | Affects                                     | If it is false                                                                     |
|------------|---------------------------------------------|------------------------------------------------------------------------------------|
| AS-1       | Step 2 (SOLANADEXA-17, SOLANADEXA-18)       | Step 2 needs another way to test the router. The owner decides again.              |
| AS-2       | SOLANADEXA-10, SOLANADEXA-11, SOLANADEXA-13 | Data may be older than the NFR-2 limit. The owner must choose a bigger paid plan.  |
| AS-3       | SOLANADEXA-15                               | SOLANADEXA-15 needs another source to compare with. The owner decides again.       |
