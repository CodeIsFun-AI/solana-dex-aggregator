# Architecture — Solana DEX Aggregator, Step 1

Every section is numbered, so a task can name the sections it needs. Reasons
for the main choices are in the ADRs in `decisions/`.

---

## 1. Overview

Step 1 gives quotes only (CN-1). One backend process (ADR-001) does all of
this:

1. It reads Solana mainnet data from RPC providers, with failover (section 4).
2. It finds the pools of five DEXes, keeps the ones above the liquidity limit,
   and keeps their data fresh in memory (sections 6 and 7).
3. It answers token searches and quotes from that data (section 5), through a
   REST API (section 8).
4. It serves the web UI (section 9).

```text
 RPC providers ──> solana-rpc ──> solana-indexer ──> MarketStore (core) ──> app: REST API ──> web UI
   (free, paid)    (pool,          (uses solana-dex    (memory)               token search,
                    statistics)     adapters)                                 quote, stats
                                        │
                                        └──> PostgreSQL (saved pools and tokens)
```

Pool indexing (section 7) and the Jupiter comparison (section 8.5) are
finished after the research tasks SOLANADEXA-1, SOLANADEXA-2, and SOLANADEXA-23.

Feature IDs: this document may still use the old IDs F-01 to F-07. They are
SOLANADEXA-10 to SOLANADEXA-16 (PD-18). For example, F-02 AC 4 is
SOLANADEXA-11 AC 4.

---

## 2. Modules and Borders

### 2.1 Modules

| Module                  | Job                                                                                 | Uses Spring |
|-------------------------|-------------------------------------------------------------------------------------|-------------|
| `core`                  | Chain-neutral market model, market store, token search, route search, quote service | No          |
| `solana-rpc`            | Solana JSON-RPC client, provider pool with failover, provider statistics            | No          |
| `solana-dex`            | Solana keys and PDAs, token data, transfer fees, DEX adapters (one package per DEX)  | No          |
| `solana-indexer`        | Pool discovery, prices, liquidity limit, refresh, saved lists (after research)      | No          |
| `jupiter`               | Client for Jupiter's quote API (after research)                                     | No          |
| `app`                   | Spring Boot start, settings, HTTP API, wiring, serving the web UI, database setup   | Yes         |
| `test-support:fake-rpc` | Fake Solana RPC server for tests (section 4.4)                                      | No          |
| `web/` (npm)            | React web UI                                                                        | —           |

### 2.2 Allowed Dependencies

A module may use only the project modules in its row. The build checks this
(ADR-001).

| Module                  | May use                                       |
|-------------------------|-----------------------------------------------|
| `core`                  | nothing                                       |
| `solana-rpc`            | nothing                                       |
| `solana-dex`            | `core`                                        |
| `solana-indexer`        | `core`, `solana-rpc`, `solana-dex`            |
| `jupiter`               | `core`                                        |
| `app`                   | all modules above                             |
| `test-support:fake-rpc` | nothing                                       |

* Any module may use `test-support:fake-rpc` in its tests only.
* `core` uses only the Kotlin standard library. No framework, no JSON library,
  no logging library is needed there.
* Other libraries allowed outside `core`: SLF4J, Jackson (`solana-rpc`,
  `app`, `fake-rpc`), HdrHistogram (`solana-rpc`), BouncyCastle
  (`solana-dex`). Ask the Tech Lead before adding another library.

### 2.3 Data Flow of a Quote

1. The web UI or a script calls `GET /api/v1/quote` (section 8.3).
2. `app` checks the amount text and calls the core quote service.
3. The quote service reads the current market snapshot from the market store.
   It never waits for the chain.
4. It checks the tokens and runs the route search (sections 5.6, 5.7).
5. `app` turns the result into JSON or an error (section 8.1).

---

## 3. Settings

### 3.1 List

Settings are read once at start (PD-9, ADR-007). Owner settings are the ones
NFR-5 names.

| Key                                 | Default                                     | Owner setting | Meaning                                                                 |
|-------------------------------------|---------------------------------------------|---------------|-------------------------------------------------------------------------|
| `dexagg.rpc.providers`              | empty list                                  | Yes           | List of providers. Each has `name`, `url`, `kind` (`FREE` or `PAID`).    |
| `dexagg.rpc.request-timeout`        | `3s`                                        | No            | Time limit of one RPC call.                                             |
| `dexagg.rpc.probe-interval`         | `5s`                                        | No            | How often a failed provider is checked again.                           |
| `dexagg.indexing.liquidity-limit-usd` | `10000`                                   | Yes           | FR-4 limit in US dollars.                                               |
| `dexagg.indexing.freshness-limit`   | `10s`                                       | Yes           | NFR-2 limit.                                                            |
| `dexagg.routing.hop-limit`          | `3`                                         | Yes           | FR-5 limit.                                                             |
| `dexagg.pricing.usd-anchor-mints`   | USDC and USDT mints (below)                 | No            | Tokens that count as 1 US dollar (PD-17).                               |
| `dexagg.jupiter.base-url`           | set after research SOLANADEXA-23            | No            | Jupiter quote API address.                                              |
| `dexagg.jupiter.api-key`            | empty                                       | No            | Jupiter API key, if needed (secret).                                    |
| `spring.datasource.url`             | `jdbc:postgresql://localhost:5432/postgres` | No            | Database. Production sets its own.                                      |
| `spring.datasource.username`        | `postgres`                                  | No            | Database user.                                                          |
| `spring.datasource.password`        | `postgres`                                  | No            | Database password.                                                      |
| `server.port`                       | `8080`                                      | No            | HTTP port.                                                              |

* USDC mint: `EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v`.
  USDT mint: `Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB`.
* Provider `url` values are secrets (they hold API keys). They go only into
  `application-test.yml` or production settings (technical standards 7).

### 3.2 Checks at Start

The service stops at start, with a message that names the setting, when:

* the provider list is empty, two providers have the same name, a `url` is not
  an `http` or `https` address, or a `kind` is not `FREE` or `PAID`;
* `liquidity-limit-usd` is below 0;
* `freshness-limit`, `request-timeout`, or `probe-interval` is 0 or below;
* `hop-limit` is below 1;
* an anchor mint is not a valid Solana address.

The message never shows a provider `url`.

---

## 4. Solana RPC Access

### 4.1 JSON-RPC Client (one provider)

Interface `SolanaRpc` in `solana-rpc`. The provider pool (4.2) has the same
interface, so callers never know which provider answered.

| Method                                       | Result                                                         |
|----------------------------------------------|----------------------------------------------------------------|
| `getSlot()`                                  | The slot number.                                               |
| `getEpochInfo()`                             | Epoch, slot index, slots in epoch, absolute slot.              |
| `getAccountInfo(address)`                    | Context slot, and the account or "missing".                    |
| `getMultipleAccounts(addresses)`, up to 100  | Context slot, and one account or "missing" per address, in the same order. |
| `getProgramAccounts(programId, filters, dataSlice?)` | Context slot, and a list of address + account.         |

* Every call uses commitment `confirmed` and encoding `base64`.
  `getProgramAccounts` asks `withContext: true`.
* Filters: `dataSize(n)` and `memcmp(offset, bytes)`.
* An account has: owner (address text), lamports, executable flag, and data
  (bytes).
* Addresses are base58 text in this module. (`solana-rpc` uses no other project
  module.)
* One call sends exactly one HTTP POST. The client never retries; the pool
  does.
* Errors are one exception type with a kind:

| Kind            | When                                                    |
|-----------------|---------------------------------------------------------|
| `TRANSPORT`     | No connection, connection broken                        |
| `TIMEOUT`       | No full answer within `request-timeout`                 |
| `HTTP_STATUS`   | HTTP status other than 2xx (for example 429, 503)       |
| `RPC_ERROR`     | The JSON answer holds an `error` object (keeps code and message) |
| `BAD_RESPONSE`  | The answer cannot be read as the expected JSON          |

* After each call, the client tells an observer: provider name, method,
  duration, and the outcome (success with its context slot, or the error
  kind). Statistics (4.3) use this.

### 4.2 Provider Pool and Failover

Rules (F-01, PD-6, ADR-004):

1. Providers come from `dexagg.rpc.providers`, in that order.
2. Each provider is **up** or **down**. All start up.
3. **Choosing a provider for a call:** the next up `FREE` provider in turn
   (round robin over the up free providers). If no free provider is up, the up
   `PAID` providers in list order.
4. **A failed call** (kinds `TRANSPORT`, `TIMEOUT`, `HTTP_STATUS`,
   `BAD_RESPONSE`, or `RPC_ERROR` with any code except -32602) marks that
   provider down. The same call is then tried on the next provider by rule 3.
   Each provider is tried at most once per call.
5. `RPC_ERROR` with code -32602 (bad parameters) means our request is wrong.
   It does not mark the provider down and is not retried. The error goes to the
   caller.
6. If every provider was tried, or none is up, the call fails with
   `NoProviderAvailable`, which holds the last error of each provider tried.
7. **Recovery:** every `probe-interval`, each down provider gets one `getSlot`
   call. If it answers, it is up again and rule 3 uses it again at once. Only
   down providers are probed, so a paid provider that was never used gets no
   requests (F-01 AC 2).
8. Many threads use the pool at the same time. State changes are safe for
   threads.
9. Log at `WARN` when a provider goes down, at `INFO` when it is up again. Log
   the name, never the URL.

### 4.3 Provider Statistics

Collected in memory from the observer of 4.1, from the start of the service
(FR-11). Interface `RpcStatistics` gives a snapshot:

| Field              | Rule                                                                                         |
|--------------------|----------------------------------------------------------------------------------------------|
| `startedAt`        | When the statistics started (service start).                                                 |
| per provider, in settings order: |                                                                                |
| `name`, `kind`     | From the settings.                                                                           |
| `requests`         | Every call sent to this provider, also probes and failed calls.                              |
| `errors`           | Every call that failed, whatever the kind (also -32602).                                     |
| `p80`, `p90`, `p95`, `p99` | Response time of all calls (success and failure), in whole milliseconds, with HdrHistogram. 0 when there are no calls. |
| `dataDelaySeconds` | See below. `null` ("not known") until the provider gives its first slot (PD-16).             |

**Data delay** (FR-11): each successful answer gives a slot (the context slot,
or the result of `getSlot`). For each provider, keep its highest slot. Let
`maxSlot` be the highest slot of all providers. Then:

`dataDelaySeconds = (maxSlot − provider's highest slot) × 0.4`, rounded to one
decimal place. (0.4 seconds is the planned time of one Solana slot.) The
provider with the newest data shows 0 (F-07 AC 2).

### 4.4 Fake RPC Server for Tests

Module `test-support:fake-rpc` (ADR-008). It acts like one Solana RPC
provider. It uses the JDK built-in HTTP server and Jackson.

**Snapshot file** (JSON) that loads its accounts:

| Field      | Meaning                                                     |
|------------|-------------------------------------------------------------|
| `slot`     | Start slot                                                  |
| `epoch`    | Epoch for `getEpochInfo`                                     |
| `accounts` | List of `pubkey`, `owner`, `lamports`, `executable`, `data` (base64) |

**JSON-RPC methods:** `getSlot`, `getEpochInfo`, `getAccountInfo`,
`getMultipleAccounts`, `getProgramAccounts` (filters `dataSize` and `memcmp`,
optional `dataSlice`), with the same request and answer shapes as Solana.
Every answer's `context.slot` is the current slot. The slot changes only when
the test changes it.

**Modes:**

| Mode        | Behaviour                                                            |
|-------------|----------------------------------------------------------------------|
| `UP`        | Answers normally.                                                    |
| `DOWN`      | Answers every JSON-RPC call with HTTP 503.                           |
| `HANG`      | Does not answer until the client gives up (longer than 30 seconds).  |
| `RPC_ERROR` | Answers with a JSON-RPC error, code -32005.                          |

**Control from Kotlin tests:** start on a free port (port 0) and get the URL;
set the mode; set the slot; put or remove an account; read the number of
requests per method; reset the counts; stop.

**Control from outside** (for QA, when started with its `main`, arguments
`--port` and `--snapshot`):

| Endpoint                          | Action                                     |
|-----------------------------------|--------------------------------------------|
| `POST /admin/mode`                | Body `{"mode": "UP"}` (any mode above)     |
| `POST /admin/slot`                | Body `{"slot": 123}`                       |
| `PUT /admin/accounts`             | Body: a list of accounts as in the snapshot; adds or replaces them |
| `DELETE /admin/accounts/{pubkey}` | Removes one account                        |
| `GET /admin/requests`             | Number of requests per method              |
| `POST /admin/requests/reset`      | Sets the counts to 0                       |

Admin endpoints work in every mode. JSON-RPC calls go to `POST /`.

---

## 5. Core (chain-neutral)

All of this is in the `core` module (ADR-003).

### 5.1 Tokens

* `TokenId`: chain name (for example `solana`) and address text.
* `Token`: `id`, `symbol` (text; empty when the chain data has none, PD-13),
  `decimals` (0 to 255).
* `ChainRules` (given by the chain module, for example `solana-dex`):
  * `chain`: the chain name;
  * `looksLikeAddress(text)`: true if the text has the form of an address on
    this chain;
  * `maxTokenAmount`: the largest amount of the smallest unit (Solana:
    18,446,744,073,709,551,615).

### 5.2 Pool Contract

Interface `Pool`:

| Member                     | Meaning                                                                          |
|----------------------------|----------------------------------------------------------------------------------|
| `id`                       | Chain name and pool address.                                                     |
| `dex`                      | DEX display name (6.5), for example `Raydium CLMM`.                              |
| `tokenA`, `tokenB`         | The two `TokenId`s.                                                              |
| `dataTime`                 | When the pool data was read from the chain (5.4). `null` if it has no live data. |
| `quote(input, amountIn)`   | Output for an exact input amount (below).                                        |

`quote(input: TokenId, amountIn: BigInteger)` returns one of:

* `Filled(amountOut)`: the amount the next holder really gets, after every pool
  fee and every token transfer fee (PD-11). Can be 0 for a tiny input.
* `NotEnoughLiquidity`: the pool data the service holds cannot take the whole
  input amount (PD-15).

Rules: `input` is `tokenA` or `tokenB`; `amountIn` is above 0. The function
uses only data inside the object: no I/O, no clock, no shared changing state.
It is safe to call from many threads at once. If `dataTime` is `null`, it
returns `NotEnoughLiquidity`.

### 5.3 Market Snapshot and Market Store

* `MarketSnapshot`: an immutable set of pools and their tokens.
  * It holds only pools that are **indexed** (the indexer puts in no other
    pools). So a token is in the snapshot only if it has at least one indexed
    pool (FR-17).
  * Every token of every pool is in its token map. A token with no pool is not.
  * It gives: the token for an address; the pools of a token; the pools between
    two tokens.
  * Building a snapshot of 10,000 pools takes less than 100 ms.
* `MarketStore`: holds the current snapshot.
  * `current()`: the snapshot now. Readers never see a half-made snapshot.
  * `publish(snapshot)`: replaces the snapshot as a whole.
  * It starts with an empty snapshot.
  * Only the indexer publishes. Tests may publish their own snapshots.

### 5.4 Data Time, Data Age, and Freshness

* A pool's `dataTime` is the time the service **received** the RPC answer that
  held its data. If the pool was built from several answers, it is the
  earliest of them. The indexer sets it (section 7).
* `age(pool, now) = now − dataTime`.
* A pool is **fresh** when `dataTime` is not `null` and its age is at most the
  freshness limit (FR-6, NFR-2).
* The data age of a route is the largest age of its pools, at the time of the
  quote (FR-6, F-04 AC 5). The API shows it in whole milliseconds.
* Code that needs "now" takes a `java.time.Clock`.

### 5.5 Token Search

`TokenSearch.search(snapshot, query)` (F-03). The query is trimmed first.

| Step | Rule                                                                                                  | Result                    |
|------|-------------------------------------------------------------------------------------------------------|---------------------------|
| 1    | The query is empty, or longer than 64 characters.                                                     | Symbol result, empty      |
| 2    | A token in the snapshot has an address exactly equal to the query (same case).                        | Address result: that token |
| 3    | `ChainRules.looksLikeAddress(query)` is true.                                                         | Token not found           |
| 4    | Otherwise: every token with a non-empty symbol equal to the query, ignoring case (`Locale.ROOT`) (PD-12). Sorted by address. | Symbol result (may be empty) |

* A token with an empty symbol is never found in step 4 (PD-13).
* `findByAddress(snapshot, address)` gives the token or "not found", for the
  quote service.

### 5.6 Route Search

`RouteSearch` (ADR-005). Inputs: snapshot, input token, output token, amount,
hop limit, freshness limit, now.

1. A **path** is a list of tokens from the input token to the output token,
   with no token twice, and 1 to hop-limit hops. Each hop needs at least one
   pool between its two tokens.
2. For one path, the amount moves hop by hop. At each hop, take the fresh pool
   with the most output for the amount that arrives. A pool that returns
   `NotEnoughLiquidity` is skipped. If no fresh pool of a hop can take the
   amount, the path cannot take the amount.
3. The best route is the path with the most final output. Ties: fewer hops,
   then the pool addresses of the hops compared in text order.
4. The result is the same as checking every path. The inner algorithm is the
   Developer's choice.
5. **Speed budget:** on a made-up snapshot of 10,000 constant-product pools and
   3,000 tokens, where each of 2 hub tokens is in 30 % of the pools, a 3-hop
   search takes less than 300 ms (middle value of 10 runs, after 5 warm-up
   runs), between two hubs and between two small tokens.

A found route has: its hops (pool, token in, token out, amount in, amount out),
the input amount, the output amount, and its data age.

### 5.7 Quote Service and Outcomes

`QuoteService.quote(inputAddress, outputAddress, amount)` in `core`. It reads
the hop limit and freshness limit from its constructor and the time from a
`Clock`. It checks in this order and returns the **first** outcome that
applies:

| Order | Check                                                                                       | Outcome                |
|-------|---------------------------------------------------------------------------------------------|------------------------|
| 1     | Amount is 0 or less, or above `ChainRules.maxTokenAmount` (PD-3, PD-14)                     | `AmountNotValid`       |
| 2     | Input or output token is not in the snapshot (F-03)                                         | `TokenNotFound`        |
| 3     | Input and output token are the same (PD-3)                                                  | `SameToken`            |
| 4     | No path exists within the hop limit, counting every pool, fresh or not (PD-2)              | `NoRouteFound`         |
| 5     | Paths exist, but on every path some hop has no fresh pool (FR-6)                           | `DataTooOld`           |
| 6     | Paths with fresh pools exist, but none can take the whole amount (PD-15)                    | `NotEnoughLiquidity`   |
| 7     | Otherwise                                                                                   | `Found(route)`         |

The amount text checks (not a whole number) are done in `app` before this
call (section 8.3).

---

## 6. Solana Tokens and DEX Adapters

All of this is in the `solana-dex` module.

### 6.1 Keys and Program Addresses

* `Pubkey`: 32 bytes, shown as base58 text.
* `findProgramAddress(seeds, programId)`: the standard Solana rule. Try bump
  255 down to 0; hash `seeds + [bump] + programId + "ProgramDerivedAddress"`
  with SHA-256; the first hash that is **not** a valid Ed25519 point is the
  address (BouncyCastle checks the point).
* `SolanaChainRules` (implements `ChainRules`, 5.1): chain `solana`; text looks
  like an address when base58 decodes it to exactly 32 bytes; max amount
  18,446,744,073,709,551,615.

| Program               | Address                                         |
|-----------------------|-------------------------------------------------|
| SPL Token             | `TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA`   |
| Token-2022            | `TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb`   |
| Metaplex Token Metadata | `metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s` |
| Clock sysvar          | `SysvarC1ock11111111111111111111111111111111`   |

### 6.2 Token Data

From the mint account and its metadata. The indexer reads the accounts; this
module only decodes them.

* **Decimals:** byte 44 of the mint data, for both token programs.
* **Token-2022 extensions:** after byte 165 comes the account type byte (1 =
  mint), then entries of: type (u16), length (u16), value.
* **Transfer fee** (extension type 1, `TransferFeeConfig`): holds an older and
  a newer fee, each with epoch (u64), maximum fee (u64), and basis points
  (u16). The newer fee applies when the current epoch is at least its epoch;
  else the older one. Fee = `ceil(amount × basisPoints / 10,000)`, but not more
  than the maximum fee. A mint with no such extension has no fee.
* **Symbol** (PD-12, PD-13), first found wins:
  1. Token-2022 `TokenMetadata` extension (type 19) in the mint: after
     update authority (32 bytes) and mint (32 bytes), the name (u32 length +
     bytes), then the symbol (u32 length + bytes).
  2. Metaplex metadata account at `findProgramAddress(["metadata", Metaplex
     program, mint], Metaplex program)`: after key (1 byte), update authority
     (32), mint (32), and name (u32 length + bytes), the symbol (u32 length +
     bytes).
  3. Else the symbol is empty.
  Remove `\u0000` characters and spaces at the ends of the symbol.

### 6.3 Solana Pools and Transfer Fees

Every DEX adapter builds a `SolanaPool`, which implements `Pool` (5.2). Its
`quote` does, in this order:

1. Input transfer fee: `netIn = amountIn − fee(input mint, amountIn)`. If
   `netIn` is 0, the result is `Filled(0)`.
2. DEX math on `netIn`: gives a gross output, or `NotEnoughLiquidity`.
3. Output transfer fee: `amountOut = grossOut − fee(output mint, grossOut)`.

The DEX math gets the amount after the input fee, and must not take a transfer
fee again. The epoch for the fee comes from the build context (6.4).

### 6.4 DEX Adapter Contract

Interface `DexAdapter`, one per DEX:

| Member                                                  | Meaning                                                                                   |
|---------------------------------------------------------|-------------------------------------------------------------------------------------------|
| `dexName`                                               | Display name (6.5).                                                                       |
| `programId`                                             | The DEX program address.                                                                  |
| `decodePool(address, account)`                          | The pool's fixed data (`PoolStatic`), or `null` if the account is not a pool of this DEX (wrong owner, size, or type tag). |
| `PoolStatic`                                            | Pool address, mint A, mint B, vault A, vault B, and the DEX's own fixed data.             |
| `liveAccounts(static, poolAccount)`                     | The other accounts to read in this refresh, from the current pool account: vaults, config, tick or bin arrays, extensions (6.5). |
| `buildPool(static, poolAccount, accounts, context)`     | A `SolanaPool`, or a build failure with a reason. `accounts` maps each address of `liveAccounts` to its account or "missing". |
| `BuildContext`                                          | Current epoch, chain time (from the Clock sysvar), `dataTime` (5.4), and the mint data (6.2) of both mints. |

* A refresh reads pool accounts first, then their live accounts (two steps),
  because the tick or bin arrays depend on the current price in the pool
  account.
* A pool that cannot swap now (disabled, not open yet, wrong state) gives a
  build failure. It is not published.
* Finding all pool addresses (discovery) is **not** in this contract yet. It is
  added after research SOLANADEXA-1.

### 6.5 The Five DEXes

Follow the current open-source program code of each DEX. The math must give the
same whole-number result as the program, with the same rounding. If the code is
different from this table, ask the Tech Lead.

| DEX (display name) | Program                                         | Pool account | Live accounts                                                                                 | Math source |
|--------------------|-------------------------------------------------|--------------|-----------------------------------------------------------------------------------------------|-------------|
| `Raydium AMM v4`   | `675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8`  | `AmmInfo`    | Both vaults                                                                                   | `raydium-io/raydium-amm`, swap base in. Reserves are the vault amounts minus the amounts waiting as profit (`need_take_pnl`). |
| `Raydium CPMM`     | `CPMMoo8L3F4NbTegBCKVNunggL7H1ZpdTHKxQB5qKP1C`  | `PoolState`  | Both vaults, the `AmmConfig` account                                                          | `raydium-io/raydium-cp-swap`, swap base input. Reserves are vault amounts minus fees owed (protocol, fund, and creator fees). |
| `Raydium CLMM`     | `CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK`  | `PoolState`  | Both vaults, `AmmConfig`, tick array bitmap extension, the tick array of the current price and the next 3 initialized tick arrays in each direction (from the bitmaps) | `raydium-io/raydium-clmm`, swap with exact input. |
| `Orca Whirlpools`  | `whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc`   | `Whirlpool`  | Both vaults, the tick arrays at the current start index and the next 3 start indexes in each direction (a missing array has no liquidity), the oracle account when the pool uses an adaptive fee | `orca-so/whirlpools`, swap with exact input. Support both tick array formats (fixed and dynamic). |
| `Meteora DLMM`     | `LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo`   | `LbPair`     | Both reserves (vaults), bin array bitmap extension if it exists, the bin array of the active bin and the next 3 bin arrays with liquidity in each direction | `MeteoraAg/dlmm-sdk` and the DLMM program, swap with exact input. The fee depends on time: use the chain time from the build context. |

* "Not enough liquidity" (5.2) for the concentrated DEXes (CLMM, Whirlpools,
  DLMM): the input is not used up within the arrays the service read.
* For the constant-product DEXes (AMM v4, CPMM), any amount can be taken.

### 6.6 Tests for Adapters

* **Decoding:** real mainnet accounts, read once with curl from a provider and
  saved as base64 fixtures. The fixture file names the source and the slot.
* **Math:** at least 10 vectors per DEX: both directions, small and large
  amounts, crossing ticks or bins (concentrated DEXes), a not-enough-liquidity
  case (concentrated DEXes), and a mint with a transfer fee. Vectors come from
  the DEX's official TypeScript SDK, or from the program's own tests. If a
  script made them, it is committed in `solana-dex/test-vectors/<dex>/` with a
  short README, so the vectors can be made again.

---

## 7. Pool Indexing

### 7.1 Fixed Now

* The `solana-indexer` module is the only part that publishes to the market
  store (5.3).
* It reads the chain only through the provider pool (4.2).
* It uses the DEX adapters (6.4) to decode pools and build `Pool` objects, and
  the token data decoders (6.2) for mints.
* It reads the current epoch and the Clock sysvar in each refresh, for the
  build context.
* It sets `dataTime` by the rule in 5.4.
* It publishes only indexed pools: liquidity above the limit (FR-4). A token
  with no price counts as 0 US dollars (PD-17). Prices come from the pools,
  with the anchor mints (3.1) at 1 US dollar.
* It saves the found pools and tokens in PostgreSQL, so that after a restart
  the token search works at once and quotes say "Data too old" until the first
  refresh ends (PD-10).

### 7.2 Decided After Research

Research SOLANADEXA-1 and SOLANADEXA-2 decide, with new ADRs: how pools are found, how often
and by which calls pool data is refreshed, the exact price rule, the database
tables, the acceptance test setup (technical standards 10), and the most time
each of these can take:

* a new pool, or a pool that crosses the limit, is added or removed (SOLANADEXA-11 AC 4);
* pool data is fresh again after a restart (PD-10);
* the first indexing ends on the very first start (PD-10).

Section 7 is finished then.

---

## 8. HTTP API

### 8.1 General Rules

* Base path: `/api/v1`. JSON in UTF-8. Amounts and times as in technical
  standards 13.
* Errors use one form:

```text
{ "error": { "code": "TOKEN_NOT_FOUND", "message": "Token not found." } }
```

| Code                   | HTTP | Message                                                         | Source |
|------------------------|------|-----------------------------------------------------------------|--------|
| `AMOUNT_NOT_VALID`     | 400  | `Amount not valid.`                                             | PD-3, PD-14 |
| `SAME_TOKEN`           | 400  | `Input and output token are the same.`                          | PD-3   |
| `TOKEN_NOT_FOUND`      | 404  | `Token not found.`                                              | F-03   |
| `NO_ROUTE_FOUND`       | 422  | `No route found between these tokens.`                          | PD-2   |
| `NOT_ENOUGH_LIQUIDITY` | 422  | `Not enough liquidity for this amount. A smaller amount may work.` | PD-15 |
| `DATA_TOO_OLD`         | 503  | `Pool data is too old. Try again in a few seconds.`             | FR-6   |
| `INTERNAL_ERROR`       | 500  | `Internal error.`                                               | —      |

* An unexpected exception gives `INTERNAL_ERROR` and is logged at `ERROR`. No
  stack trace goes to the client.
* No token prices appear in any answer (FX-5).

### 8.2 Token Search

`GET /api/v1/tokens?query={text}` (F-03, section 5.5).

| Case                  | HTTP | Body                                                    |
|-----------------------|------|---------------------------------------------------------|
| Symbol result         | 200  | `{"tokens": [ {token}, ... ]}`, may be empty            |
| Address result        | 200  | `{"tokens": [ {token} ]}`                               |
| Token not found       | 404  | error `TOKEN_NOT_FOUND`                                 |
| `query` missing       | 200  | `{"tokens": []}`                                        |

`{token}` is `{"mint": "...", "symbol": "...", "decimals": 6}`. `symbol` is
`""` when the token has none (PD-13).

### 8.3 Quote

`GET /api/v1/quote?inputMint={address}&outputMint={address}&amount={digits}`
(F-04).

* `amount` must be 1 to 30 characters, digits `0-9` only. Otherwise
  (missing, a sign, a dot, a letter, a space) → `AMOUNT_NOT_VALID`. Then the
  core checks of 5.7 apply.
* A missing `inputMint` or `outputMint` → `TOKEN_NOT_FOUND`.
* Success, HTTP 200:

```text
{
  "inputToken":  {token},
  "outputToken": {token},
  "inAmount":  "1500000000",
  "outAmount": "212345678",
  "dataAgeMs": 2300,
  "route": [
    { "dex": "Raydium CLMM", "pool": "<address>",
      "input": {token}, "output": {token},
      "inAmount": "1500000000", "outAmount": "212345678" }
  ]
}
```

* Each outcome of 5.7 maps to its error code in 8.1.
* Only exact input exists (FX-3): there is no parameter for exact output.

### 8.4 Provider Statistics

`GET /api/v1/rpc-providers/stats` (F-07, section 4.3). HTTP 200:

```text
{
  "startedAt": "2026-10-27T10:00:00Z",
  "providers": [
    { "name": "free-1", "kind": "FREE",
      "requests": 120, "errors": 2,
      "responseTimeMs": { "p80": 90, "p90": 120, "p95": 150, "p99": 300 },
      "dataDelaySeconds": 0.4 }
  ]
}
```

* Providers in settings order. `dataDelaySeconds` is `null` when not known
  (PD-16).
* No URL and no credit count (FX-16).

### 8.5 Jupiter Comparison

Defined after research SOLANADEXA-23 (AS-3).

---

## 9. Web UI

### 9.1 Pages and Serving

| Path     | Page                         | Feature |
|----------|------------------------------|---------|
| `/`      | Quote                        | F-05    |
| `/stats` | RPC provider statistics      | F-07    |

* A link bar at the top links the pages. The comparison page (SOLANADEXA-15)
  is added after research SOLANADEXA-23.
* The backend serves the built files. A path that is not under `/api` and is
  not a file gives `index.html`, so that page addresses work when typed.
* The UI calls only the API of section 8.

### 9.2 Token Picker

A part used twice on the quote page (F-03, F-05 AC 1).

* The user types a symbol or an address and presses Enter or a "Search"
  button. The picker calls `GET /api/v1/tokens`.
* It lists each result with its symbol and its full mint. A token with an
  empty symbol shows only its mint (PD-13).
* The user clicks one result to pick it. The picked token shows its symbol (or
  mint) and its mint.
* An empty result shows `No matching tokens.` A `TOKEN_NOT_FOUND` error shows
  the API message.

### 9.3 Quote Page

* Two token pickers (input, output), an amount field, and a "Get quote"
  button. No wallet and no swap action (FX-7).
* The amount is typed in token units, for example `1.5` (PD-4). Before calling
  the API, the page checks it: digits with at most one dot, above 0, at most as
  many decimal places as the input token has, and not above the maximum amount
  once turned into the smallest unit. If a check fails, the page shows
  `Amount not valid.` (the same text as the API) and does not call the API.
* The page turns the amount into the smallest unit with string or `BigInt`
  math, and calls `GET /api/v1/quote`.
* A success shows: each hop (DEX name, token in → token out, by symbol, or by
  mint when the symbol is empty), the input amount, and the output amount in
  token units (exact, no rounding), and the data age in seconds with one
  decimal place.
* An error shows the API `message` only, with no route and no amount.

### 9.4 Statistics Page

* Loads `GET /api/v1/rpc-providers/stats` when opened, and again when the user
  presses "Refresh".
* A table with one row per provider: name, kind, requests, errors, p80, p90,
  p95, p99 (ms), data delay (seconds). A `null` data delay shows `not known`.
* It shows `startedAt`.

---

## 10. Database

* PostgreSQL, schema `dexagg`. Flyway migrations live in
  `app/src/main/resources/db/migration`. The first migration only creates the
  schema.
* The tables for pools and tokens come with the indexing tasks after research
  (7.2).
* The database holds no live pool data and no statistics (ADR-002).

---

## 11. Failures

| Failure                                  | What happens                                                                                          |
|------------------------------------------|-------------------------------------------------------------------------------------------------------|
| One provider fails                       | The pool marks it down and tries the next provider (4.2). Statistics count the error.                 |
| All providers fail                       | RPC calls fail with `NoProviderAvailable`. The indexer keeps the last data; pools get old; quotes give `DATA_TOO_OLD`. Probes go on; when a provider answers, work goes on with no restart (F-01 AC 6). |
| An account cannot be decoded             | That pool is not built and not published. Log at `WARN`, once per pool until it changes.              |
| A pool cannot swap now                   | Build failure (6.4); not published.                                                                   |
| Bad settings                             | The service does not start; the message names the setting (3.2).                                       |
| Database not reachable at start          | The service does not start, with a clear message.                                                     |
| Unexpected error in an HTTP request      | `INTERNAL_ERROR` (8.1), logged at `ERROR`.                                                            |

---

## 12. Security

* **No private keys** (NFR-4): the service never makes, reads, stores, or asks
  for a private key. Step 1 has no signing code.
* **Secrets:** provider URLs and the Jupiter key are only in settings. They are
  never logged, never in an API answer, and never committed (technical
  standards 7).
* **Inputs:** every query parameter is checked (8.2, 8.3). Long texts are
  refused or cut by the rules there.
* **Chain data:** the decoders check the account owner and the data size before
  reading, so a wrong or broken answer cannot crash the service.
* There are no user accounts and no API keys (FX-8), and no rate limit
  (FX-14). The API has no CORS setup, because the UI is served from the same
  address.
