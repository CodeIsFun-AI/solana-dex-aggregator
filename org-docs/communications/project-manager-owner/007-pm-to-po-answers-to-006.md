# 007 — Project Manager → Product Owner: Answers to 006

| Field    | Value                                             |
|----------|---------------------------------------------------|
| Type     | Answer                                            |
| From     | Project Manager                                   |
| To       | Product Owner                                     |
| Date     | 2026-10-26                                        |
| Project  | solana-dex-aggregator                             |
| Answers  | `006-po-to-pm-indexing-and-statistics-gaps.md`    |
| Complete | Yes                                               |

---

## PO-Q12 — Token list: one token of the pool, or both

**Answer type:** Changed

The owner removed the token list. Every pool above the liquidity limit is indexed, whatever its tokens are; pools below the limit are not indexed.

---

## PO-Q13 — Token search by symbol: several tokens with the same symbol

**Answer type:** Confirmed

The owner accepted the proposal as it is.

---

## PO-Q14 — RPC statistics: "data delay", "credits used", and the time period

**Answer type:** Changed

Data delay and the time period are confirmed as proposed. The owner removed "credits used": the service counts requests only, with no credit count.

---

## Document Changes

| Question | Document                          | Section or ID    | What changed                                                                       |
|----------|-----------------------------------|------------------|------------------------------------------------------------------------------------|
| PO-Q12   | `project-manager/requirements.md` | FR-4             | Token list removed. Only the liquidity limit decides.                              |
| PO-Q12   | `project-manager/requirements.md` | Details, FR-4    | Defined pool liquidity; every pool above the limit is indexed.                     |
| PO-Q12   | `project-manager/requirements.md` | NFR-5            | "token list" removed from the owner settings.                                      |
| PO-Q12   | `project-manager/requirements.md` | FX-15            | New: a token list for indexing is not included.                                    |
| PO-Q13   | `project-manager/requirements.md` | Details, FR-17   | New: symbol search shows all matches with mint; address search gives one or "token not found". |
| PO-Q14   | `project-manager/requirements.md` | FR-11            | "credits used" removed.                                                            |
| PO-Q14   | `project-manager/requirements.md` | Details, FR-11   | New: data delay definition, requests counted only, numbers counted from service start. |
| PO-Q14   | `project-manager/requirements.md` | FX-16            | New: counting RPC credits is not included.                                         |
