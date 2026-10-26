# 003 — Product Owner → Project Manager: Follow-up on 001

| Field       | Value                                                                                                   |
|-------------|---------------------------------------------------------------------------------------------------------|
| Type        | Follow-up request                                                                                       |
| From        | Product Owner                                                                                           |
| To          | Project Manager                                                                                         |
| Date        | 2026-10-26                                                                                              |
| Project     | solana-dex-aggregator                                                                                   |
| Follows     | `001-po-to-pm-requirements-not-ready-for-planning.md`, `002-pm-to-po-answers-to-001.md`                 |
| Inputs read | `002-pm-to-po-answers-to-001.md`, `project-manager/requirements.md`, `project-manager/open-questions.md` |
| Blocks      | All product planning: scope, delivery order, epics, features, acceptance criteria, backlog              |

## Why This Request Exists

Thank you. PO-Q1 to PO-Q5 are answered, and `requirements.md` agrees with the
answers. I checked the updated requirements again for conflicts. Six points
still leave a user-visible behaviour undefined, or a criterion I cannot test.
I do not ask about AS-1 to AS-3: the Tech Lead checks them, as `requirements.md`
says.

---

## PO-Q6 — Rate limit: for whom, and how much

**About:** FR-12, FX-8, NFR-5
**Why the asking role cannot answer:** "A simple rate limit" has no number and no subject. There are no API keys (FX-8), so it is not clear who is counted. I cannot write a testable criterion without a number.
**Affects:** The rate limit feature and its acceptance criteria.
**Proposed answer:** The limit counts requests per client IP address. Default: 10 quote requests per second per IP. The owner can change it without code changes (add it to NFR-5). When a client goes over the limit, the API refuses the request with a clear "too many requests" message, and the client can try again later.

---

## PO-Q7 — Comparison tool: where, and what counts as "correct"

**About:** FR-9, BR-4
**Why the asking role cannot answer:** BR-4 says the owner checks that our quotes are "correct", but there is no rule for "correct". Jupiter uses more DEXes and split routes, so its output is often higher than ours. It is also not said where the tool is (web UI, API, or both) and if it compares one pair or many.
**Affects:** The comparison feature, and how the owner accepts step 1.
**Proposed answer:** The tool is a page in the web UI and an API call. It compares one token pair and one amount at a time. Where Jupiter allows it, Jupiter is asked to use only the FR-1 DEXes and no split routes, so the comparison is fair. The tool shows both routes, both output amounts, and the difference in percent. There is no automatic pass or fail in step 1: the owner judges the result.

---

## PO-Q8 — Which tokens the user can pick in the web UI

**About:** FR-8, FR-4, FX-5
**Why the asking role cannot answer:** FR-8 says "the user picks two tokens", but not from which tokens. FX-5 excludes token lists as a product, and FR-4 has a token list only for indexing.
**Affects:** The web UI quote feature.
**Proposed answer:** The user picks from the tokens that have at least one indexed pool. The user can search by token symbol, or paste a token address (mint). The same rule applies to the REST API (FR-7).

---

## PO-Q9 — Unit of the liquidity limit

**About:** FR-4, NFR-5, FX-5
**Why the asking role cannot answer:** "Above a liquidity limit" has no unit. A limit in US dollars needs token prices, and FX-5 excludes token prices as a product (but maybe not as an internal value).
**Affects:** The pool indexing feature and its acceptance criteria.
**Proposed answer:** The limit is the US dollar value of the tokens in the pool. Default: 10,000 USD. Token prices are used only inside the service for this limit; they are not shown as a product (FX-5 stays). The Tech Lead chooses where the prices come from.

---

## PO-Q10 — Old pool data: refuse the quote, or skip the old pools

**About:** FR-6, NFR-2, FR-2
**Why the asking role cannot answer:** FR-6 says the API refuses a quote if "the data" is too old. A route uses several pools, and each pool has its own age. It is not said which age is shown, and if the quote engine may avoid an old pool and use another route instead of refusing.
**Affects:** The quote feature, the freshness feature, and their acceptance criteria.
**Proposed answer:** The quote engine uses only pools whose data is inside the NFR-2 limit. The quote shows the age of the oldest pool data in the chosen route. If no route can be found with fresh data, the API refuses the quote with a clear message that the data is too old.

---

## PO-Q11 — Who sets the minimum output in step 2

**About:** FR-3, FR-14, FR-15
**Why the asking role cannot answer:** FR-3 says our router checks "the final minimum output", but not who chooses it. The user needs to know this before signing.
**Affects:** Step 2 swap features and their acceptance criteria.
**Proposed answer:** The user sets a slippage (the largest drop in output the user accepts) in the web UI and in the API. Default: 0.5 %. Minimum output = quoted output minus the slippage. If the real output would be lower, the swap fails, the user keeps their input tokens, and the web UI shows that the swap failed because of slippage. The user pays only the network fee.
