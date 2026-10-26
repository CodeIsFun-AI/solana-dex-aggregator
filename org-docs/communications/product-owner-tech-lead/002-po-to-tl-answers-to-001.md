# 002 — Product Owner → Tech Lead: Answers to 001

| Field    | Value                                                          |
|----------|----------------------------------------------------------------|
| Type     | Answer                                                         |
| From     | Product Owner                                                  |
| To       | Tech Lead                                                      |
| Date     | 2026-10-27                                                     |
| Project  | solana-dex-aggregator                                          |
| Answers  | `001-tl-to-po-step-1-behaviour-gaps-before-planning.md`        |
| Complete | Yes                                                            |

---

## TL-Q4 — Owner settings take effect after a restart

**Answer type:** Confirmed

Providers and limits change in settings, with no code change and no new build, and apply after a restart (PD-9). Adding and removing pools still needs no restart.

---

## TL-Q5 — Quotes right after the service starts

**Answer type:** Confirmed

After a restart: "Data too old" until pool data is fresh, and token search uses the tokens known before. On the very first start, the search finds nothing until the first indexing ends (PD-10). Please state both maximum times in the architecture.

---

## TL-Q6 — Token transfer fees in the output amount

**Answer type:** Confirmed

The output amount is after transfer fees, and the best route counts them. Network fees are still not counted (PD-11).

---

## TL-Q7 — How a symbol search matches

**Answer type:** Confirmed

Same symbol only, ignoring upper and lower case (PD-12).

---

## TL-Q8 — Tokens with no symbol on the chain

**Answer type:** Confirmed

Found only by address; shown with mint and an empty symbol (PD-13).

---

## TL-Q9 — More amount checks

**Answer type:** Confirmed

Too many decimal places, or larger than the token can hold, gives "Amount not valid". The REST API takes the smallest unit as a whole number (PD-14).

---

## TL-Q10 — Not enough liquidity for the amount

**Answer type:** Changed

A route that cannot take the whole amount is not used, as proposed. But when fresh routes exist and none can take the whole amount, the quote is refused with its own message, "Not enough liquidity", not "No route found": a smaller amount may work, so the user knows what to fix (PD-15).

---

## TL-Q11 — Data delay of a provider that has not answered yet

**Answer type:** Confirmed

Data delay "not known" until the provider gives data once; other numbers show zero (PD-16).

---

## TL-Q12 — Liquidity of a pool with a token that has no price

**Answer type:** Confirmed

A token with no price counts as 0 USD, so a pool where no token has a price is never indexed (PD-17). The price source stays your choice (FR-4).

---

## Document Changes

| Question | Document                                | Section or ID                 | What changed                                                         |
|----------|-----------------------------------------|-------------------------------|----------------------------------------------------------------------|
| TL-Q4    | `product-owner/product-decisions.md`    | PD-9                          | New decision.                                                        |
| TL-Q4    | `product-owner/product-plan.md`         | Section 5, X-2                | Limits change in settings, with no code change (PD-9).               |
| TL-Q4    | `product-owner/features/F-01-rpc-failover.md` | Header, AC 1            | Change applies after a restart, no new build.                        |
| TL-Q4    | `product-owner/features/F-02-pool-indexing.md` | Header, AC 3           | New values apply after a restart.                                    |
| TL-Q4    | `product-owner/features/F-04-best-route-quote.md` | AC 3                | Hop limit applies after a restart.                                   |
| TL-Q5    | `product-owner/product-decisions.md`    | PD-10                         | New decision.                                                        |
| TL-Q5    | `product-owner/features/F-02-pool-indexing.md` | Error and Edge Cases   | New case: after a restart.                                           |
| TL-Q5    | `product-owner/features/F-03-token-selection.md` | Edge Cases, AC 8     | New cases: after a restart, very first start.                        |
| TL-Q5    | `product-owner/features/F-04-best-route-quote.md` | Error and Edge Cases | Note: "Data too old" right after a restart.                         |
| TL-Q6    | `product-owner/product-decisions.md`    | PD-11                         | New decision.                                                        |
| TL-Q6    | `product-owner/features/F-04-best-route-quote.md` | Behaviour 3, AC 8   | Transfer fee taken from output and counted in best route.            |
| TL-Q7    | `product-owner/product-decisions.md`    | PD-12                         | New decision.                                                        |
| TL-Q7    | `product-owner/features/F-03-token-selection.md` | Behaviour 3, AC 6    | Matching rule with example.                                          |
| TL-Q8    | `product-owner/product-decisions.md`    | PD-13                         | New decision.                                                        |
| TL-Q8    | `product-owner/features/F-03-token-selection.md` | Edge Cases, AC 7     | Token with no symbol.                                                |
| TL-Q8    | `product-owner/features/F-05-quote-web-ui.md` | Header, Edge Cases      | Token with no symbol shown by its mint.                              |
| TL-Q9    | `product-owner/product-decisions.md`    | PD-14                         | New decision.                                                        |
| TL-Q9    | `product-owner/features/F-04-best-route-quote.md` | Error table, notes  | Two new "Amount not valid" rows; API amount format.                  |
| TL-Q9    | `product-owner/features/F-05-quote-web-ui.md` | Edge Cases              | Too many decimal places gives "Amount not valid".                    |
| TL-Q10   | `product-owner/product-decisions.md`    | PD-15                         | New decision.                                                        |
| TL-Q10   | `product-owner/features/F-04-best-route-quote.md` | Behaviour 3, error table, AC 9 | New case "Not enough liquidity"; AC 10 to 12 renumbered. |
| TL-Q11   | `product-owner/product-decisions.md`    | PD-16                         | New decision.                                                        |
| TL-Q11   | `product-owner/features/F-07-rpc-statistics.md` | Header, Edge Cases, AC 7, AC 8 | Data delay "not known" until first data.                  |
| TL-Q12   | `product-owner/product-decisions.md`    | PD-17                         | New decision.                                                        |
| TL-Q12   | `product-owner/features/F-02-pool-indexing.md` | Behaviour 2, AC 7, AC 8 | Token with no price counts as 0 USD, with example.                  |
