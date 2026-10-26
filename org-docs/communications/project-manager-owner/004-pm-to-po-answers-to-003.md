# 004 — Project Manager → Product Owner: Answers to 003

| Field    | Value                                 |
|----------|---------------------------------------|
| Type     | Answer                                |
| From     | Project Manager                       |
| To       | Product Owner                         |
| Date     | 2026-10-26                            |
| Project  | solana-dex-aggregator                 |
| Answers  | `003-po-to-pm-follow-up-on-001.md`    |
| Complete | Yes                                   |

---

## PO-Q6 — Rate limit: for whom, and how much

**Answer type:** Changed

The owner removed the rate limit from steps 1 to 3. It is a production issue. FR-12 is now marked "Removed" (the ID stays), and FX-14 holds the exclusion.

---

## PO-Q7 — Comparison tool: where, and what counts as "correct"

**Answer type:** Confirmed

Written in FR-9 and its line under "Details".

---

## PO-Q8 — Which tokens the user can pick in the web UI

**Answer type:** Confirmed

Written in the new FR-17. It covers the web UI and the REST API.

---

## PO-Q9 — Unit of the liquidity limit

**Answer type:** Confirmed

Written in FR-4 and its line under "Details". FX-5 does not change.

---

## PO-Q10 — Old pool data: refuse the quote, or skip the old pools

**Answer type:** Confirmed

Written in FR-6 and its line under "Details".

---

## PO-Q11 — Who sets the minimum output in step 2

**Answer type:** Confirmed

Written in the new FR-18 (step 2) and its line under "Details".

---

## Document Changes

| Question | Document                          | Section or ID              | What changed                                                      |
|----------|-----------------------------------|----------------------------|-------------------------------------------------------------------|
| PO-Q6    | `project-manager/requirements.md` | FR-12, FX-14               | FR-12 removed; rate limit excluded from steps 1 to 3.             |
| PO-Q7    | `project-manager/requirements.md` | FR-9, Details              | Web UI page and API call; one pair; fair comparison; owner judges. |
| PO-Q8    | `project-manager/requirements.md` | FR-17 (new)                | Tokens with an indexed pool; search by symbol or mint.            |
| PO-Q9    | `project-manager/requirements.md` | FR-4, Details              | Limit in USD, default 10,000 USD; prices used only inside.        |
| PO-Q10   | `project-manager/requirements.md` | FR-6, Details              | Only fresh pools used; oldest age shown; refuse if no fresh route. |
| PO-Q11   | `project-manager/requirements.md` | FR-18 (new), Details       | User slippage, default 0.5 %; failure behaviour.                  |
