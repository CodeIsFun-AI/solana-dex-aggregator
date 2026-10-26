# 001 — Tech Lead → Product Owner: Step 1 Behaviour Gaps Before Planning

| Field       | Value                                                                                                   |
|-------------|---------------------------------------------------------------------------------------------------------|
| Type        | Request                                                                                                 |
| From        | Tech Lead                                                                                               |
| To          | Product Owner                                                                                           |
| Date        | 2026-10-27                                                                                              |
| Project     | solana-dex-aggregator                                                                                   |
| Follows     | —                                                                                                       |
| Inputs read | `product-plan.md`, `product-decisions.md`, F-01 to F-07, `requirements.md`, `00-brief.md`               |
| Blocks      | Architecture and all step 1 tasks                                                                       |

## Why This Request Exists

In my technical scan I found cases where the design would choose behaviour the
user sees. Each question has a proposed answer, so you can confirm it.

---

## TL-Q4 — Owner settings take effect after a restart

**About:** F-01 AC 1, F-02 AC 3, F-04 AC 3, NFR-5, FR-11
**Why the asking role cannot answer:** the criteria say "without a code change" but not "without a restart". The owner sees the difference.
**Affects:** configuration design, F-01, F-02, F-04 tasks.
**Proposed answer:** the owner changes the providers, the liquidity limit, the freshness limit, and the hop limit in a settings file (or environment values), then restarts the service. No code change and no new build. After the restart the new values apply. The F-07 statistics start from zero, as after any restart. Adding and removing pools while the service runs (F-02 AC 4) still needs no restart.

---

## TL-Q5 — Quotes right after the service starts

**About:** F-02, F-03, F-04, FR-6, PD-2
**Why the asking role cannot answer:** the user sees a message in this case, and no feature names it.
**Affects:** F-03 and F-04 error handling.
**Proposed answer:** the service saves the list of indexed pools and tokens in the database. After a restart, until the pool data is fresh again, quotes are refused with "Data too old" (waiting helps), and the token search works from the saved list. On the very first start, with an empty database, the token search finds nothing ("token not found" by address, empty result by symbol) until the first indexing is done. The architecture states how long these take at most.

---

## TL-Q6 — Token transfer fees in the output amount

**About:** FR-2, F-04 AC 1, FX-4
**Why the asking role cannot answer:** it changes the output amount the user sees, and which route is best.
**Affects:** quote math, F-04 tasks.
**Proposed answer:** some tokens (Token-2022 tokens with a "transfer fee") take a fee each time they move. This fee is not a pool fee and not a network fee. The quote subtracts it, so the output amount is what the user really gets, and the best route is chosen with it. Network fees are still not counted (FX-4).

---

## TL-Q7 — How a symbol search matches

**About:** FR-17, F-03 AC 1
**Why the asking role cannot answer:** "matching" can mean the same symbol, or a symbol that starts with the text. The user sees different results.
**Affects:** F-03 tasks, F-05 token picker.
**Proposed answer:** a symbol search finds tokens whose symbol is the same as the text, ignoring upper and lower case. Example: "usdc" finds "USDC"; "USD" does not find "USDC". The symbol comes from the token's data on the chain.

---

## TL-Q8 — Tokens with no symbol on the chain

**About:** FR-17, F-03
**Why the asking role cannot answer:** the user sees how these tokens are shown and found.
**Affects:** F-03, F-04, F-05 tasks.
**Proposed answer:** some tokens have no symbol in their chain data. They can be found only by address. They are shown with their mint and an empty symbol, in the search and in routes.

---

## TL-Q9 — More amount checks

**About:** PD-3, PD-4, F-04 AC 6, F-05 AC 4
**Why the asking role cannot answer:** these are refusals the user sees.
**Affects:** F-04, F-05 tasks.
**Proposed answer:** an amount is also "Amount not valid" when it has more decimal places than the token allows (example: 1.1234567 USDC, where USDC has 6), or when it is larger than the largest amount the token can hold on Solana. The REST API takes amounts in the token's smallest unit, as a whole number (my technical choice, PD-4); the web UI uses token units.

---

## TL-Q10 — Not enough liquidity for the amount

**About:** FR-2, PD-2, F-04 error table
**Why the asking role cannot answer:** the user sees a message, and the F-04 table has no case for it.
**Affects:** quote engine, F-04 tasks.
**Proposed answer:** a route whose pools cannot take the whole input amount is not used. If no route can take the whole amount, the quote is refused with "No route found", because waiting does not help (as in PD-2). Example: a quote for an amount larger than all pools between the two tokens can take.

---

## TL-Q11 — Data delay of a provider that has not answered yet

**About:** FR-11, F-07 AC 1, F-01 AC 2
**Why the asking role cannot answer:** F-07 AC 1 asks for a data delay for every provider, but the paid backup gets no requests while the free providers work (F-01 AC 2), so its delay cannot be measured.
**Affects:** F-07 tasks.
**Proposed answer:** a provider that has not given any data since the start shows its data delay as "not known", not a number. All other numbers show zero. As soon as it answers once, the delay is a number.

---

## TL-Q12 — Liquidity of a pool with a token that has no price

**About:** FR-4, F-02 AC 2, FX-5, FX-15
**Why the asking role cannot answer:** it decides which pools are indexed, so which routes the user can get.
**Affects:** pricing and indexing design, F-02 tasks.
**Proposed answer:** I take prices from the pools themselves: USDC and USDT count as 1 USD, and other tokens get a price through pools that connect them to a token with a price. A token with no price counts as 0 USD in a pool's liquidity. So a pool of two tokens with no price is never indexed. Example: a pool with 6,000 USD of SOL and 1 million of an unknown token counts as 6,000 USD, below the default limit.
