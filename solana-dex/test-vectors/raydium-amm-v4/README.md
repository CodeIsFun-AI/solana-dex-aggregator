# Raydium AMM v4 swap vectors

`vectors.csv` is made by `make_vectors.py` (`python3 -I make_vectors.py > vectors.csv`).

* The formula is `Calculator::swap_base_in` of `raydium-io/raydium-amm`: the fee is rounded up, the output is
  rounded down. The script writes it again in plain Python integers, so the Kotlin code is checked by separate code.
* The reserves of the real pools come from the saved mainnet fixtures in `src/test/resources/fixtures`
  (`raydium-amm-*`, each names its source and slot). Three synthetic reserve sets cover tiny amounts, fee rounding,
  and very large numbers.
* The vectors are not copied from the Raydium SDK or the program's own tests; they come from this script.
