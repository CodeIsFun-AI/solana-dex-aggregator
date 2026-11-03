// Makes spot-price.csv: the raw price (smallest unit of token B per smallest unit of token A) of the saved Whirlpool
// pool fixtures by the official Orca core SDK (sqrtPriceToPrice with decimals 0 and 0). The square root price is the
// u128 at byte 65 of the pool account. Run: npm install && node make_prices.mjs
import fs from "node:fs";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { sqrtPriceToPrice } = require("@orca-so/whirlpools-core");
const dir = "../../src/test/resources/fixtures/";
console.log("fixture,sqrtPriceX64,rawPrice");
for (const name of ["orca-whirlpools-sol-usdc-ts4-pool", "orca-whirlpools-adaptive-ts1-pool"]) {
  const lines = fs.readFileSync(dir + name + ".b64", "utf8").split("\n").filter((l) => l.trim() && !l.startsWith("#"));
  const data = Buffer.from(lines.join(""), "base64");
  const sqrt = data.readBigUInt64LE(65) + (data.readBigUInt64LE(73) << 64n);
  console.log([name, sqrt.toString(), sqrtPriceToPrice(sqrt, 0, 0)].join(","));
}
