# Raydium CLMM swap vectors

`vectors.csv` is made by `make_vectors.py` (`python3 -I make_vectors.py > vectors.csv`). The test reads a copy of it:
`src/test/resources/vectors/raydium-clmm.csv`.

* The math is the plain exact-input swap of `raydium-io/raydium-clmm` master (`programs/amm/src`: `tick_math.rs`,
  `liquidity_math.rs`, `sqrt_price_math.rs`, `swap_math.rs`, `instructions/swap.rs`), with the fee taken from the input
  (ADR-017). The script writes it again in plain Python integers, so the Kotlin code is checked by separate code.
  The script also checks `get_sqrt_price_at_tick` at the lowest and highest tick against the constants of the program.
* The pools are the two saved mainnet SOL/USDC pools in `src/test/resources/fixtures` (`raydium-clmm-sol-usdc-ts1-*`
  with tick spacing 1 and fee 0.01 %, and `raydium-clmm-sol-usdc-ts10-*` with tick spacing 10 and fee 0.05 %). Each
  fixture file names its source and slot. The tick arrays of a fixture are the one of the current price and the next three
  initialized ones in each direction, as the adapter reads them.
* Columns: `pool`, `direction` (`a_to_b` is token 0 in, `b_to_a` is token 1 in), `amountIn`, `amountOut` (the gross
  output, before any transfer fee) or `NOT_ENOUGH`, `ticksCrossed` (information; the test does not use it).
* Each pool and direction has nine amounts, from 1 smallest unit to more than the arrays can take. 36 vectors: 28 give
  a number (with 0 to 108 ticks crossed), 8 give `NOT_ENOUGH` (the input is not used up inside the arrays read).
* The vectors are not copied from the Raydium SDK or the program's own tests; they come from this script. No Rust
  toolchain is needed. The script was not checked against the program on chain.
* One check against the official SDK (`@raydium-io/raydium-sdk-v2`, `SwapMathUtil.computeSwap`, fee on input) was made
  by hand when the script was written: 3,000 random swap steps (random prices, ticks, liquidity, amounts, fee rates) gave
  the same price, input, output, and fee as the script. That check is not part of the build.
* The vector of a Token-2022 mint with a transfer fee runs through `SolanaPool` in `RaydiumClmmSwapTest`.
