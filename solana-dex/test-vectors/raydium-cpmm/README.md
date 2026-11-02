# Raydium CPMM swap vectors

`vectors.csv` is made by `make_vectors.py` (`python3 -I make_vectors.py > vectors.csv`).

* The formula is `CurveCalculator::swap_base_input` of `raydium-io/raydium-cp-swap`: the trade fee and the creator
  fee are rounded up, the output is rounded down. The script writes it again in plain Python integers, so the
  Kotlin code is checked by separate code.
* The reserves and rates of the real pools come from the saved mainnet fixtures in `src/test/resources/fixtures`
  (`raydium-cpmm-*`, each names its source and slot). Real pools of these fixtures have the creator fee off, so five
  synthetic sets cover the creator fee modes (both tokens, only token 0, only token 1, switched off), and very
  large numbers.
* The vectors are not copied from the Raydium SDK or the program's own tests; they come from this script.
* The vector of a Token-2022 mint with a transfer fee runs through `SolanaPool` in `RaydiumCpmmAdapterTest`.
