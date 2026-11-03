# Raydium CLMM spot price vectors

`make_prices.mjs` reads the saved CLMM pool fixtures (`src/test/resources/fixtures/raydium-clmm-*-pool.b64`) and
prints the price of the official Raydium SDK v2 (`SqrtPriceMath.sqrtPriceX64ToPrice`, version in `package.json`).
The output is `src/test/resources/vectors/raydium-clmm-spot-price.csv`.

    npm install && node make_prices.mjs > ../../src/test/resources/vectors/raydium-clmm-spot-price.csv

The Orca and DLMM price files are made by `make_prices.mjs` in `../orca-whirlpools` and `../meteora-dlmm` the same way.
