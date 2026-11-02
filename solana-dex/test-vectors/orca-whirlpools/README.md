# Orca Whirlpools swap vectors

`vectors.csv` is made by `make_vectors.mjs` with the official Orca SDK. The test reads a copy of it:
`src/test/resources/vectors/orca-whirlpools.csv`.

```text
npm install
node make_vectors.mjs > vectors.csv
cp vectors.csv ../../src/test/resources/vectors/orca-whirlpools.csv
```

* The expected outputs come from `swapQuoteByInputToken` of `@orca-so/whirlpools-core` 3.1.1 (pinned in
  `package.json` and `package-lock.json`). This is the Rust code of `orca-so/whirlpools` compiled to WebAssembly, so the
  vectors do not come from the Kotlin code. The slippage is 0, and the quote is the gross output (no transfer fee).
* The pools are the two saved mainnet pools in `src/test/resources/fixtures` (each fixture file names its source and slot):
  * `sol-usdc-ts4`: SOL/USDC, tick spacing 4, fee 0.04 %, static fee, the fixed tick array format, nine tick arrays.
  * `adaptive-ts1`: an adaptive fee pool, tick spacing 1, the dynamic tick array format, three tick arrays, and the oracle.
    One position covers ticks -13315 to -13308, so the price sits on its lower edge: a swap down stops after a few
    units, a swap up can take about 10^17 units.
  The script decodes the accounts itself, in plain JavaScript, and gives the SDK the same arrays as the adapter reads
  (the array of the current tick, or of the tick plus one spacing for B to A, then the next ones in the direction).
* Columns: `pool`, `direction` (`a_to_b` is token A in, `b_to_a` is token B in), `amountIn`, `timestamp` (the chain time
  in seconds; it matters only for the adaptive fee), `amountOut` (the gross output) or `NOT_ENOUGH` (the SDK cannot use
  up the input in the arrays given), `ticksCrossed` (information; the test does not use it for the result).
* The adaptive pool is quoted at four times after the last oracle update (1759761190): inside the filter period, in the
  decay period, after the decay period, and after the reference age limit. The same amount gives other outputs.
* `ticksCrossed` is the number of initialized ticks in the direction of the swap that change the output when their
  liquidity is set to 0. The test only checks that some vectors cross at least two ticks in each direction.
* The vector of a Token-2022 mint with a transfer fee runs through `SolanaPool` in `OrcaWhirlpoolsSwapTest`.
