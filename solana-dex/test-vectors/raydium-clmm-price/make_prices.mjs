// Makes spot-price.csv: the price of the saved Raydium CLMM pool fixtures by the official Raydium SDK
// (SqrtPriceMath.sqrtPriceX64ToPrice), read from the pool accounts' square root price (offset 253, u128) and decimals
// (offsets 233, 234). Price = token 1 per token 0 in whole tokens. Run: npm install && node make_prices.mjs
import fs from "node:fs";
import BN from "bn.js";
import { SqrtPriceMath } from "@raydium-io/raydium-sdk-v2";

const dir = "../../src/test/resources/fixtures/";
console.log("fixture,decimals0,decimals1,sqrtPriceX64,price");
for (const name of ["raydium-clmm-sol-usdc-ts1-pool", "raydium-clmm-sol-usdc-ts10-pool"]) {
  const lines = fs.readFileSync(dir + name + ".b64", "utf8").split("\n").filter((l) => l.trim() && !l.startsWith("#"));
  const data = Buffer.from(lines.join(""), "base64");
  const sqrt = new BN(data.subarray(253, 269), "le");
  const price = SqrtPriceMath.sqrtPriceX64ToPrice(sqrt, data[233], data[234]);
  console.log([name, data[233], data[234], sqrt.toString(), price.toString()].join(","));
}
