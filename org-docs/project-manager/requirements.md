# Requirements — Solana DEX Aggregator

Status: **Confirmed by the owner on 2026-10-26.** Technology constraints
(CN-4, CN-5, CN-8 to CN-11) confirmed on 2026-10-27. NFR-7 changed on
2026-10-27 (no Docker Compose).

---

## 1. Vision

A Solana DEX aggregator, modeled on Jupiter. A DEX (decentralized exchange)
is an on-chain program that holds liquidity pools and swaps tokens. An
aggregator reads the pools of many DEXes and finds the best way to do a swap.

* **Who it is for:** a learning project and internal tool for the owner. It
  may become a public product later.
* **Step 1 (MVP 1):** index pools of the main Jupiter DEXes on Solana mainnet,
  and find the best route for a swap. It gives quotes only. It builds no
  transactions and has no contracts.
* **Step 2:** our own router program on Solana devnet, with real swaps signed
  by the user's wallet.
* **Step 3:** split routes (one swap split over several routes).
* **What it is not:** not a full copy of Jupiter. No limit orders, DCA,
  perpetuals, or token price product. Only Solana is built, but the design
  allows other chains later.

A **route** is the list of pools a swap goes through. A **hop** is one pool in
the route. Example: SOL→USDC is 1 hop; SOL→USDC→BONK is 2 hops.
A **quote** is the route and the output amount for a given input.

---

## 2. Business Requirements

| ID   | Requirement                                                                                                  |
|------|--------------------------------------------------------------------------------------------------------------|
| BR-1 | Build a Solana DEX aggregator that copies the most important DEX sources of Jupiter and its swap quote and route. |
| BR-2 | Deliver in steps: step 1 (MVP 1) quotes without contracts, step 2 our router on devnet, step 3 split routes.  |
| BR-3 | The product is a learning project and internal tool first. It may become public later.                      |
| BR-4 | The owner can check that our quotes are correct by comparing them with Jupiter.                              |

---

## 3. Functional Requirements

| ID    | Requirement                                                                                                                                                       | Step |
|-------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|------|
| FR-1  | Index the pools of these DEXes on Solana mainnet-beta: Raydium AMM v4, Raydium CLMM, Raydium CPMM, Orca Whirlpools, Meteora DLMM.                                  | 1    |
| FR-2  | Give a quote for an exact input amount: the best route and the output amount. Best route = the most output tokens after all pool fees. Network fees are not counted. | 1    |
| FR-3  | Write and deploy our own router program on Solana devnet. It runs a whole multi-hop route in one transaction and checks the final minimum output.                 | 2    |
| FR-4  | Index only pools whose liquidity is worth more than a limit in US dollars (default 10,000 USD). The owner sets the limit. There is no token list.                   | 1    |
| FR-5  | A route has up to 3 hops. The owner can change this number.                                                                                                       | 1    |
| FR-6  | Each quote uses only pools whose data is within the NFR-2 limit, and shows the age of the oldest pool data in its route. No fresh route: the API refuses the quote. | 1    |
| FR-7  | A REST API gives quotes.                                                                                                                                          | 1    |
| FR-8  | A web UI: the user picks two tokens and an amount, and sees the best route and the output amount. No wallet and no swap in step 1.                                | 1    |
| FR-9  | A comparison tool, in the web UI and the API: for one token pair and one amount, it gets a quote from Jupiter's quote API and from ours, and shows the difference. | 1    |
| FR-10 | Read chain data from several free RPC providers, with a paid provider as backup. If one provider fails, the service uses another.                                 | 1    |
| FR-11 | Statistics for each RPC provider: number of requests, errors, response time (80th, 90th, 95th, 99th percentile), and data delay. Shown in the API and the web UI.    | 1    |
| FR-12 | Removed. Rate limiting is not part of steps 1 to 3 (FX-14).                                                                                                       | —    |
| FR-13 | Create our own test pools on devnet with the FR-1 DEX programs, where those programs exist on devnet. The indexer also reads these devnet pools.                  | 2    |
| FR-14 | The API builds an unsigned swap transaction through our router. The user's wallet signs it.                                                                       | 2    |
| FR-15 | The web UI connects a wallet (for example Phantom) and runs the swap on devnet.                                                                                   | 2    |
| FR-16 | Split routes: one swap is split over several routes. This works in the quote engine on mainnet data and in our router on devnet.                                  | 3    |
| FR-17 | The user picks tokens from those with at least one indexed pool, by symbol or by token address (mint). This applies to the web UI (FR-8) and the REST API (FR-7).   | 1    |
| FR-18 | The user sets a slippage (default 0.5 %) in the web UI and the API. Minimum output = quoted output minus slippage. A lower real output makes the swap fail.         | 2    |

**Acceptance of step 2:** a multi-hop swap through our router succeeds on devnet.

**Details:**

* **FR-4:** the liquidity of a pool is the value in US dollars of all tokens
  it holds. Every pool above the limit is indexed, whatever its tokens are.
  Pools below the limit are not indexed (FX-15). The service uses token
  prices only inside, for this limit. It does not show them as a product
  (FX-5). The Tech Lead chooses where the prices come from.
* **FR-6:** if no route has fresh data, the API refuses the quote with a
  clear message that the data is too old.
* **FR-9:** where Jupiter allows it, the tool asks Jupiter to use only the
  FR-1 DEXes and no split routes, so the comparison is fair. The tool shows
  both routes, both output amounts, and the difference in percent. In step 1
  there is no automatic pass or fail: the owner judges the result (BR-4).
* **FR-11:**
  * **Data delay** of a provider: how far its newest data is behind the
    newest data from all providers, in seconds.
  * The service counts requests only. It does not count RPC credits (FX-16).
  * All numbers are counted from the start of the service. They start again
    from zero after a restart.
* **FR-17:** many tokens use the same symbol. Example: many tokens call
  themselves "USDC".
  * A search by symbol shows every matching token that has an indexed pool,
    each with its token address (mint). The user picks one. The API returns
    all matches in the same way.
  * A search by token address gives exactly one token, or a clear "token not
    found" message.
* **FR-18:** slippage is the largest drop in output the user accepts. If the
  swap fails because of slippage, the user keeps their input tokens and pays
  only the network fee. The web UI shows that the swap failed because of
  slippage.

### Not Included

| ID    | Not included                                                                         | Why                                                         |
|-------|--------------------------------------------------------------------------------------|-------------------------------------------------------------|
| FX-1  | Our own on-chain contracts in step 1.                                                | The brief says so.                                          |
| FX-2  | Swap transactions in step 1. Step 1 gives quotes only.                               | Owner decision.                                             |
| FX-3  | "Exact output" swaps (the user says how much they get) in step 1.                    | Owner decision. Step 1 supports only exact input.           |
| FX-4  | Network fees in the best route choice in step 1.                                     | Owner decision.                                             |
| FX-5  | Limit orders, DCA (buying in small parts over time), perpetuals, token lists and token prices as a product. | Owner decision, for steps 1 and 2.       |
| FX-6  | Our own DEX or pools on mainnet. Step 2 has only the router and test pools on devnet. | Owner decision.                                            |
| FX-7  | A wallet in the web UI in step 1.                                                    | Owner decision. It comes in step 2 (FR-15).                 |
| FX-8  | Platform fee, user accounts, API keys.                                               | Owner decision.                                             |
| FX-9  | Other chains, such as EVM chains. Only the design allows them (NFR-3).               | Owner decision.                                             |
| FX-10 | Split routes before step 3.                                                          | Owner decision.                                             |
| FX-11 | Analysis of past swaps.                                                              | Future improvement, step 4 or later. Its scope is not defined yet. |
| FX-12 | A check of the RPC budget in step 1.                                                 | Owner decision.                                             |
| FX-13 | Elasticsearch in step 1.                                                             | Not needed: there is no full-text search.                   |
| FX-14 | A rate limit on the API, in steps 1 to 3.                                            | Owner decision. It is a production issue.                   |
| FX-15 | A token list to choose pools for indexing. Only the liquidity limit decides.         | Owner decision (FR-4).                                      |
| FX-16 | Counting RPC credits used in step 1. FR-11 counts requests only.                     | Owner decision.                                             |

---

## 4. Non-Functional Requirements

| ID    | Requirement                                                                                                                         |
|-------|-------------------------------------------------------------------------------------------------------------------------------------|
| NFR-1 | Speed: the API returns a quote in less than 500 ms for 95 of 100 requests, on a local machine.                                      |
| NFR-2 | Freshness: pool data is at most 10 seconds old. The owner can change this limit.                                                   |
| NFR-3 | Extensibility: adding a new chain (for example an EVM chain) or a new DEX does not need changes in the routing core.               |
| NFR-4 | Security: the server holds no private keys, in any step. Only the user's wallet signs.                                             |
| NFR-5 | Configuration: the owner changes the liquidity limit, hop limit, freshness limit, and RPC providers without code changes.             |
| NFR-6 | Availability: if one RPC provider fails, the service keeps working with another one (FR-10).                                       |
| NFR-7 | The whole system runs locally: one backend process (started with Gradle or as a jar) and the web UI, using the PostgreSQL that runs on the machine. Every setting, also the database connection, can be changed, so production can use other values. |

**Details:**

* **NFR-7:** the owner decided this on 2026-10-27. No Docker Compose file is
  written in steps 1 to 3. The automated tests may use Docker to start a
  throwaway test database. They never use the owner's own database.

---

## 5. Constraints

| ID    | Constraint                                                                                                 | Source       |
|-------|------------------------------------------------------------------------------------------------------------|--------------|
| CN-1  | Step 1 has no smart contracts. It only indexes pools and finds routes ("aggregating" means routing, FR-2). | Brief        |
| CN-2  | Step 2 puts our own contracts on a Solana test network: devnet.                                            | Brief, owner |
| CN-3  | The DEX list copies the most important DEX sources of Jupiter (FR-1).                                      | Brief        |
| CN-4  | Backend: Kotlin on Java 25. Kotlin is used only for the backend.                                           | Brief, owner |
| CN-5  | Preferred tools, used only when the system needs them. Details below.                                      | Brief, owner |
| CN-6  | Step 1 reads Solana mainnet-beta.                                                                          | Owner        |
| CN-7  | Only Solana is built.                                                                                      | Owner        |
| CN-8  | Web UI: React with TypeScript.                                                                             | Owner        |
| CN-9  | On-chain programs (the step 2 router): Rust, the main language of Solana programs.                         | Owner        |
| CN-10 | One backend service with a modular design: separate modules with clear borders, not one single module.     | Owner        |
| CN-11 | Step 1 technologies: Spring Boot 4, Gradle, PostgreSQL, live pool data in memory.                          | Owner        |

**Details:**

* **CN-5:** these are the owner's preferred tools. A tool is used only when the
  system needs that kind of tool. Then the preferred tool is used, not another
  one of the same kind.
  * Database: PostgreSQL.
  * Cache: Redis.
  * Message queue: Kafka. Example: if a message queue is needed, use Kafka,
    not RabbitMQ or ActiveMQ.
  * Search: Elasticsearch. Not used in step 1 (FX-13).
* **CN-9:** the Tech Lead chooses the framework for the program, for example
  Anchor.
* **CN-10:** each inner part, for example RPC access, pool indexing, and
  quotes, is its own module. The Tech Lead chooses the modules.
* **CN-11:** the owner approved this list on 2026-10-27. "Live pool data in
  memory" means the service keeps the current pool data in its own memory.
  Redis and Kafka are not used in step 1, because one service has nothing to
  share or send between services. They can be added later by CN-5.
  On 2026-10-27 the owner removed Docker Compose from this list (NFR-7).

---

## 6. Assumptions

The Tech Lead checks these before they are final. If one is false, the Tech
Lead tells the Product Owner, and the Project Manager asks the owner again.

| ID   | Assumption                                                                                                   | If false                                   |
|------|--------------------------------------------------------------------------------------------------------------|--------------------------------------------|
| AS-1 | The FR-1 DEX programs, or enough of them, exist on devnet, so we can create test pools there (FR-13).        | Step 2 needs another way to test the router. |
| AS-2 | Free RPC plans plus a paid backup can keep pool data within the NFR-2 limit.                                 | The owner must choose a bigger paid plan.  |
| AS-3 | Jupiter's public quote API can be used for the comparison tool (FR-9).                                       | FR-9 needs another source to compare with. |

---

## 7. Stakeholders

| Stakeholder | Role                                                                    |
|-------------|-------------------------------------------------------------------------|
| The owner   | Asks for the product, decides its scope, and is the first user.         |
| End users   | The owner and internal users for now. Maybe public users later (BR-3).  |
