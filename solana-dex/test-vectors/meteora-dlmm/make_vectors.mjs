// Makes vectors.csv for the Meteora DLMM exact-input swap.
//
// The expected outputs come from the official DLMM SDK: `swapQuote` of `@meteora-ag/dlmm` (see README.md for the
// version). The Kotlin code is not used here. The pairs are the saved mainnet fixtures in
// src/test/resources/fixtures (meteora-dlmm-*; each file names its source and slot). The script decodes the accounts
// with the SDK's own account coder and gives `swapQuote` the same bin arrays as the adapter reads.
//
// Run:  npm install && node make_vectors.mjs > vectors.csv
//       (then copy vectors.csv to src/test/resources/vectors/meteora-dlmm.csv)
// Columns: pool, direction (a_to_b = token X in, b_to_a = token Y in), amountIn, timestamp (chain time in seconds; it
// matters for the variable fee), amountOut (the gross output, no transfer fee) or NOT_ENOUGH (the SDK cannot use up
// the input in the bin arrays given), binsCrossed (information: bins between the active bin and the last bin filled).
import { readFileSync, readdirSync } from "node:fs";
import { createRequire } from "node:module";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const require = createRequire(import.meta.url);
// The package's CommonJS build replaces module.exports with the DLMM class and copies the named exports onto it.
const DLMM = require("@meteora-ag/dlmm");
const { createProgram, deriveBinArray, deriveBinArrayBitmapExtension } = DLMM;
const { Connection, PublicKey } = require("@solana/web3.js");
const BN = require("bn.js");

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), "../../src/test/resources/fixtures");
const program = createProgram(new Connection("http://127.0.0.1:1")); // only for its account coder; no call is made

function fixture(name) {
  const text = readFileSync(join(FIXTURES, `meteora-dlmm-${name}.b64`), "utf8");
  return Buffer.from(text.split("\n").filter((l) => l.trim() && !l.startsWith("#")).join(""), "base64");
}

const plainMint = { tlvData: Buffer.alloc(0) }; // no transfer fee; the transfer fee runs through SolanaPool in Kotlin
const clock = { epoch: new BN(5) };

// Offsets (seconds) from the last update time of the pair: inside the filter period, inside the decay period, after it.
// `label` is the pool column; `functionType` or `collectFeeMode`, when set, overwrites pair byte 35 or byte 36 before
// decoding (a saved pair with the byte changed, as in research SOLANADEXA-80 section 1.2), so the SDK reads the bins as
// a liquidity mining pair or the pair as fee mode 1. The last entry is a real mainnet pair whose byte 36 is 1.
const PAIRS = [
  { name: "sol-usdc-bs10", label: "sol-usdc-bs10", address: "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y", offsets: [0, 100, 1000] },
  { name: "sol-usdc-bs4", label: "sol-usdc-bs4", address: "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6", offsets: [0, 100, 1000] },
  { name: "extension-bs2", label: "extension-bs2", address: "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b", offsets: [0, 60, 500] },
  {
    name: "sol-usdc-bs10",
    label: "sol-usdc-bs10-liquidity-mining",
    address: "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y",
    offsets: [0, 100, 1000],
    functionType: 1,
  },
  {
    name: "sol-usdc-bs10",
    label: "sol-usdc-bs10-fee-mode-1",
    address: "BGm1tav58oGcsQJehL9WXBFXF7D27vZsKefj4xJKD5Y",
    offsets: [0, 100, 1000],
    collectFeeMode: 1,
  },
  {
    name: "sol-usdc-bs4",
    label: "sol-usdc-bs4-fee-mode-1",
    address: "5rCf1DM8LjKTw4YqhnoLcngyZYeNnQqztScTogYHAS6",
    offsets: [0, 100, 1000],
    collectFeeMode: 1,
  },
  {
    name: "extension-bs2",
    label: "extension-bs2-fee-mode-1",
    address: "HDhWhQCBrSh9xNWmNtsTi86eWj3yCoEiaRodjgNydo1b",
    offsets: [0, 60, 500],
    collectFeeMode: 1,
  },
  {
    name: "fee-mode-1-bs30",
    label: "fee-mode-1-bs30",
    address: "8uwFMFCUDi61rgT1e6bUuDEfaUcN6roSoL7qHkp2NtHk",
    offsets: [0, 100, 1000],
  },
];
const AMOUNTS_A_TO_B = [1n, 1000n, 1_000_000n, 1_000_000_000n, 100_000_000_000n, 3_000_000_000_000n, 5_000_000_000_000n, 100_000_000_000_000n];
const AMOUNTS_B_TO_A = [1n, 1000n, 1_000_000n, 1_000_000_000n, 100_000_000_000n, 300_000_000_000n, 1_000_000_000_000n, 3_000_000_000_000n];

console.log("pool,direction,amountIn,timestamp,amountOut,binsCrossed");
for (const pair of PAIRS) {
  const address = new PublicKey(pair.address);
  const pairBytes = fixture(`${pair.name}-pair`);
  if (pair.functionType !== undefined) pairBytes[35] = pair.functionType;
  if (pair.collectFeeMode !== undefined) pairBytes[36] = pair.collectFeeMode;
  const lbPair = program.coder.accounts.decode("lbPair", pairBytes);
  const extensionFile = `${pair.name}-extension`;
  const hasExtension = readdirSync(FIXTURES).includes(`meteora-dlmm-${extensionFile}.b64`);
  const extension = hasExtension
    ? {
        account: program.coder.accounts.decode("binArrayBitmapExtension", fixture(extensionFile)),
        publicKey: deriveBinArrayBitmapExtension(address, program.programId)[0],
      }
    : null;
  // Every bin array fixture of the pair: meteora-dlmm-<pair>-binarray<m|><index>.b64
  const prefix = `meteora-dlmm-${pair.name}-binarray`;
  const binArrays = readdirSync(FIXTURES)
    .filter((f) => f.startsWith(prefix))
    .map((f) => {
      const text = f.slice(prefix.length, -".b64".length);
      const index = text.startsWith("m") ? -Number(text.slice(1)) : Number(text);
      return {
        publicKey: deriveBinArray(address, new BN(index), program.programId)[0],
        account: program.coder.accounts.decode("binArray", fixture(`${pair.name}-binarray${text}`)),
      };
    });
  const dlmm = new DLMM(address, program, lbPair, extension, { mint: plainMint }, { mint: plainMint }, [], clock, undefined);
  const last = lbPair.vParameters.lastUpdateTimestamp.toNumber();
  const ratio = Math.log(1 + lbPair.binStep / 10000);
  for (const offset of pair.offsets) {
    const timestamp = last + offset;
    for (const aToB of [true, false]) {
      for (const amount of aToB ? AMOUNTS_A_TO_B : AMOUNTS_B_TO_A) {
        const realNow = Date.now;
        Date.now = () => timestamp * 1000; // the SDK reads the wall clock; the vector fixes it
        let out = "NOT_ENOUGH";
        let crossed = 0;
        try {
          const q = dlmm.swapQuote(new BN(amount.toString()), aToB, new BN(0), binArrays, false);
          out = q.outAmount.toString();
          crossed = Math.abs(Math.round(Math.log(Number(q.endPrice.toString())) / ratio) - lbPair.activeId);
        } catch (e) {
          if (e.name !== "DlmmSdkError" && !String(e.message).includes("Insufficient liquidity")) throw e;
        } finally {
          Date.now = realNow;
        }
        console.log([pair.label, aToB ? "a_to_b" : "b_to_a", amount, timestamp, out, crossed].join(","));
      }
    }
  }
}
