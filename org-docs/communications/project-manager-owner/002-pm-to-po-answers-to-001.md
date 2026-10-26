# 002 — Project Manager → Product Owner: Answers to 001

| Field    | Value                                                     |
|----------|-----------------------------------------------------------|
| Type     | Answer                                                    |
| From     | Project Manager                                           |
| To       | Product Owner                                             |
| Date     | 2026-10-26                                                |
| Project  | solana-dex-aggregator                                     |
| Answers  | `001-po-to-pm-requirements-not-ready-for-planning.md`     |
| Complete | Yes                                                       |

---

## PO-Q1 — Answers to PM-Q1 to PM-Q14

**Answer type:** Changed

The owner answered all of them, with some changes: step 1 gives quotes only (no transactions), adds a quote web UI, RPC failover and statistics, a Jupiter comparison tool, and a multi-chain design. A step 3 (split routes) was added. `requirements.md` is now Confirmed; `open-questions.md` is empty.

---

## PO-Q2 — What "best route" means

**Answer type:** Confirmed

Written in FR-2, FX-3, FX-4. Up to 3 hops, configurable (FR-5).

---

## PO-Q3 — Which Jupiter features are copied, beyond the DEX list

**Answer type:** Changed

Confirmed, except the web UI: step 1 has a quote web UI with no wallet (FR-8), and step 2 has a wallet swap UI on devnet (FR-15). Analysis of past swaps is a future idea, step 4 or later (FX-11).

---

## PO-Q4 — What the step 2 contracts must do

**Answer type:** Confirmed

A router program only (FR-3, FX-6). The API builds an unsigned transaction and the wallet signs (FR-14, NFR-4).

---

## PO-Q5 — Which pools the step 2 contract swaps through on the test network

**Answer type:** Confirmed

Written in FR-13 and the step 2 acceptance line. The Tech Lead must check AS-1.

---

## Document Changes

| Question | Document                           | Section or ID                           | What changed                                                      |
|----------|------------------------------------|-----------------------------------------|-------------------------------------------------------------------|
| PO-Q1    | `project-manager/requirements.md`  | Vision, BR-1 to BR-4, FR-1 to FR-16     | Defined goal, steps 1–3, all functions per step.                  |
| PO-Q1    | `project-manager/requirements.md`  | NFR-1 to NFR-7                          | Added speed, freshness, extensibility, security, config, failover. |
| PO-Q1    | `project-manager/requirements.md`  | CN-1 to CN-7, AS-1 to AS-3, Stakeholders | Clarified constraints; added assumptions for the Tech Lead.      |
| PO-Q1    | `project-manager/open-questions.md` | Whole list                             | All questions answered and removed.                               |
| PO-Q2    | `project-manager/requirements.md`  | FR-2, FR-5, FX-3, FX-4                  | Defined best route, exact input only, hop limit.                  |
| PO-Q3    | `project-manager/requirements.md`  | FR-8, FR-15, FX-5, FX-7, FX-11          | Scope: quote UI in step 1, wallet UI in step 2, out-of-scope list. |
| PO-Q4    | `project-manager/requirements.md`  | FR-3, FR-14, FX-6, NFR-4                | Router program only; unsigned transaction signed by wallet.       |
| PO-Q5    | `project-manager/requirements.md`  | FR-13, step 2 acceptance, AS-1          | Devnet test pools; acceptance rule; check for the Tech Lead.      |
