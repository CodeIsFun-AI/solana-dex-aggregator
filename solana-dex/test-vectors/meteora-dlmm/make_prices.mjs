// Makes spot-price.csv: the raw price (smallest unit of token Y per smallest unit of token X) of the saved LbPair
// fixtures by the official DLMM SDK (getPriceOfBinByBinId, no decimals, so it is the price per lamport). The pair is
// decoded with the SDK's own account coder. Run: npm install && node make_prices.mjs
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const { createProgram, getPriceOfBinByBinId } = require("@meteora-ag/dlmm");
const { Connection } = require("@solana/web3.js");
const program = createProgram(new Connection("http://127.0.0.1:1")); // only for its account coder; no call is made
const dir = "../../src/test/resources/fixtures/";
console.log("fixture,activeId,binStep,rawPrice");
for (const name of ["meteora-dlmm-sol-usdc-bs10-pair", "meteora-dlmm-sol-usdc-bs4-pair", "meteora-dlmm-extension-bs2-pair"]) {
  const lines = readFileSync(dir + name + ".b64", "utf8").split("\n").filter((l) => l.trim() && !l.startsWith("#"));
  const pair = program.coder.accounts.decode("lbPair", Buffer.from(lines.join(""), "base64"));
  const price = getPriceOfBinByBinId(pair.activeId, pair.binStep);
  console.log([name, pair.activeId, pair.binStep, price.toString()].join(","));
}
