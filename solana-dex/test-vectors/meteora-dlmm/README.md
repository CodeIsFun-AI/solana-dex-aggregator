# Meteora DLMM swap vectors

`vectors.csv` is made by `make_vectors.mjs` with the official DLMM SDK. The test reads a copy of it:
`src/test/resources/vectors/meteora-dlmm.csv`.

```text
npm install
node make_vectors.mjs > vectors.csv
cp vectors.csv ../../src/test/resources/vectors/meteora-dlmm.csv
```

* The expected outputs come from `swapQuote` of `@meteora-ag/dlmm` **1.9.14** (pinned in `package.json` and
  `package-lock.json`). The Kotlin code is not used. The slippage is 0, and the quote is the gross output (no transfer fee).
* Why 1.9.14: ADR-022. Mainnet and devnet run the 0.12.0 DLMM program, last deployed on mainnet at slot
  **423,977,638** (2026-06-03; research SOLANADEXA-80). SDK 1.9.14 models it: limit order liquidity in the bins and a
  fee mode in the pair. SDK 1.7.5, which made the first vectors, models the program before that deployment, so its
  outputs are wrong for bins that hold orders.
* Of the 144 vectors of the three saved pairs, **21 rows changed** from 1.7.5 to 1.9.14. The other 123 rows are the
  same. The changed rows are the pairs whose bins hold non-zero order bytes and whose input reaches them; the largest
  relative change is about 4.8e-5.
* The script also makes the **liquidity mining** vectors: the pool `sol-usdc-bs10-liquidity-mining` uses the saved
  `sol-usdc-bs10` accounts with pair byte 35 set to 1 before decoding (as in research SOLANADEXA-80 section 1.2). The
  swap does not read bin bytes 112–143 in that kind of pair, so these outputs equal the 1.7.5 outputs of the same pair
  (checked when the vectors were made: 48 of 48 rows are equal).
* The script also makes the **fee mode 1** ("only Y") vectors (SOLANADEXA-101):
  * `sol-usdc-bs10-fee-mode-1`, `sol-usdc-bs4-fee-mode-1`, and `extension-bs2-fee-mode-1` use the three saved pairs
    with pair byte 36 set to 1 before decoding. They test fee mode 1 together with the order liquidity of those bins.
    Their outputs differ from the fee mode 0 vectors in 35 of the 144 rows (12, 14, and 9). For example, 1,000 in from
    X to Y gives 90, not 91, in the two SOL/USDC pairs.
  * `fee-mode-1-bs30` is a real mainnet pair whose byte 36 is already 1 (pair `8uwFMFCUDi61rgT1e6bUuDEfaUcN6roSoL7qHkp2NtHk`,
    bin step 30, function type 2, active bin -957). Its fixtures are the pair, both reserves, the bitmap extension, and
    the bin arrays -14 to -11 and -15 to -17, all read at slot 467092088.
* The SDK reads the wall clock for the variable fee. The script sets `Date.now` to the chain time of each vector.
* The pairs are the saved mainnet pairs in `src/test/resources/fixtures` (each fixture file names its source and slot):
  * `sol-usdc-bs10`: SOL/USDC, bin step 10, seven bin arrays (-38 to -32), a bitmap extension account.
  * `sol-usdc-bs4`: SOL/USDC, bin step 4, seven bin arrays (-89 to -83), no bitmap extension account.
  * `extension-bs2`: bin step 2, seven bin arrays (642 to 648, above the pair bitmap), so the bitmap extension is used.
  * `fee-mode-1-bs30`: a real fee mode 1 pair, bin step 30, seven bin arrays (-14 to -11 and -15 to -17), with a
    bitmap extension account.
  The script decodes the accounts with the SDK's account coder and gives `swapQuote` the same bin arrays as the adapter reads.
* Columns: `pool`, `direction` (`a_to_b` is token X in, `b_to_a` is token Y in), `amountIn`, `timestamp` (the chain time in
  seconds), `amountOut` (the gross output) or `NOT_ENOUGH` (the SDK cannot use up the input in the bin arrays given),
  `binsCrossed` (information: bins between the active bin and the last bin filled, from the SDK's end price; the test only
  checks that some vectors cross at least two bins in each direction).
* Each pair is quoted at three chain times after the last update of its fee state: inside the filter period, inside the
  decay period, and after the decay period. The same amount gives other outputs at other times.
* The vector of a Token-2022 mint with a transfer fee runs through `SolanaPool` in `MeteoraDlmmSwapTest`, also for
  the fee mode 1 pair (SOLANADEXA-101).
