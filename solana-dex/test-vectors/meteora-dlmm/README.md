# Meteora DLMM swap vectors

`vectors.csv` is made by `make_vectors.mjs` with the official DLMM SDK. The test reads a copy of it:
`src/test/resources/vectors/meteora-dlmm.csv`.

```text
npm install
node make_vectors.mjs > vectors.csv
cp vectors.csv ../../src/test/resources/vectors/meteora-dlmm.csv
```

* The expected outputs come from `swapQuote` of `@meteora-ag/dlmm` 1.7.5 (pinned in `package.json` and
  `package-lock.json`). The Kotlin code is not used. The slippage is 0, and the quote is the gross output (no transfer fee).
* Why 1.7.5: the DLMM program on mainnet was last deployed at slot about 423.98 million, before the saved fixtures
  (slot about 464.68 million). Version 1.7.5 models that program. Later SDK versions (1.8 and up) also model limit orders
  and a fee mode in the pair, which this program does not have.
* The SDK reads the wall clock for the variable fee. The script sets `Date.now` to the chain time of each vector.
* The pairs are the three saved mainnet pairs in `src/test/resources/fixtures` (each fixture file names its source and slot):
  * `sol-usdc-bs10`: SOL/USDC, bin step 10, seven bin arrays (-38 to -32), a bitmap extension account.
  * `sol-usdc-bs4`: SOL/USDC, bin step 4, seven bin arrays (-89 to -83), no bitmap extension account.
  * `extension-bs2`: bin step 2, seven bin arrays (642 to 648, above the pair bitmap), so the bitmap extension is used.
  The script decodes the accounts with the SDK's account coder and gives `swapQuote` the same bin arrays as the adapter reads.
* Columns: `pool`, `direction` (`a_to_b` is token X in, `b_to_a` is token Y in), `amountIn`, `timestamp` (the chain time in
  seconds), `amountOut` (the gross output) or `NOT_ENOUGH` (the SDK cannot use up the input in the bin arrays given),
  `binsCrossed` (information: bins between the active bin and the last bin filled, from the SDK's end price; the test only
  checks that some vectors cross at least two bins in each direction).
* Each pair is quoted at three chain times after the last update of its fee state: inside the filter period, inside the
  decay period, and after the decay period. The same amount gives other outputs at other times.
* The vector of a Token-2022 mint with a transfer fee runs through `SolanaPool` in `MeteoraDlmmSwapTest`.
