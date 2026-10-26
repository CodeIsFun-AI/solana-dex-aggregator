# 006 — Product Owner → Project Manager: Gaps in token list, token search, and RPC statistics

| Field       | Value                                                                                                   |
|-------------|---------------------------------------------------------------------------------------------------------|
| Type        | Request                                                                                                 |
| From        | Product Owner                                                                                           |
| To          | Project Manager                                                                                         |
| Date        | 2026-10-26                                                                                              |
| Project     | solana-dex-aggregator                                                                                   |
| Follows     | —                                                                                                       |
| Inputs read | `project-manager/requirements.md`, `project-manager/open-questions.md`, `004-pm-to-po-answers-to-003.md` |
| Blocks      | All product planning: scope, delivery order, epics, features, acceptance criteria, backlog              |

## Why This Request Exists

I closed 001 in `005-po-to-pm-closes-001.md`. Then, while I started the
features, I read `requirements.md` again in more detail. I found three more
points that leave a user-visible behaviour undefined. I am sorry I did not see
them before the closing. The plan waits for these answers.

---

## PO-Q12 — Token list: one token of the pool, or both

**About:** FR-4, NFR-5
**Why the asking role cannot answer:** FR-4 indexes "pools of tokens in a token list". A pool has two tokens. It is not said if one listed token is enough. Example: if SOL is in the list and "one token" is enough, every SOL pool is indexed, also pools of worthless tokens. This changes which pools, and so which routes, the user gets.
**Affects:** The pool indexing feature and its acceptance criteria.
**Proposed answer:** A pool below the liquidity limit is indexed only if **both** of its tokens are in the token list. Pools above the limit are always indexed.

---

## PO-Q13 — Token search by symbol: several tokens with the same symbol

**About:** FR-17
**Why the asking role cannot answer:** Many Solana tokens use the same symbol (for example, many tokens call themselves "USDC"). FR-17 does not say what the user sees then. A wrong pick gives a quote for a different token.
**Affects:** The token selection feature, the web UI, and the REST API.
**Proposed answer:** A symbol search shows every matching token that has an indexed pool, each with its token address (mint), so the user can choose the right one. The API returns all matches the same way. A search by token address gives exactly one token, or a clear "token not found" message.

---

## PO-Q14 — RPC statistics: "data delay", "credits used", and the time period

**About:** FR-11, FX-12
**Why the asking role cannot answer:** "Data delay" and "credits used" have no definition, and FR-11 does not say over which time the numbers are counted. Without this I cannot write a testable criterion.
**Affects:** The RPC statistics feature and its acceptance criteria.
**Proposed answer:**
* **Data delay:** how far the newest data from a provider is behind the newest data from all providers, in seconds.
* **Credits used:** the owner sets, per provider, how many credits each kind of request costs (no code change, add to NFR-5). The service counts the credits from that. If the owner set no cost, the screen shows "not known". There is still no budget check (FX-12).
* **Time period:** all numbers are counted from the start of the service. They start again from zero after a restart.
