// Makes vectors.csv for the Orca Whirlpools exact-input swap.
//
// The expected outputs come from the official Orca SDK: `swapQuoteByInputToken` of `@orca-so/whirlpools-core`
// (the Rust code of `orca-so/whirlpools` compiled to WebAssembly). The Kotlin code is not used here.
// The pools are the saved mainnet fixtures in src/test/resources/fixtures (orca-whirlpools-*; each file names its
// source and slot). The script decodes the accounts itself, in plain JavaScript.
//
// Run:  npm install && node make_vectors.mjs > vectors.csv
//       (then copy vectors.csv to src/test/resources/vectors/orca-whirlpools.csv)
// Columns: pool, direction (a_to_b = token A in, b_to_a = token B in), amountIn, timestamp (chain time in seconds; it
// matters only for the adaptive fee pool), amountOut (the gross output) or NOT_ENOUGH, ticksCrossed (informational).
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { swapQuoteByInputToken } from "@orca-so/whirlpools-core";

const FIXTURES = join(dirname(fileURLToPath(import.meta.url)), "../../src/test/resources/fixtures");
const TICKS = 88;

function fixture(name) {
  const text = readFileSync(join(FIXTURES, `orca-whirlpools-${name}.b64`), "utf8");
  const lines = text.split("\n").filter((l) => l.trim() && !l.startsWith("#"));
  return Buffer.from(lines.join(""), "base64");
}

function u128(b, o) {
  return b.readBigUInt64LE(o) + (b.readBigUInt64LE(o + 8) << 64n);
}
function i128(b, o) {
  const v = u128(b, o);
  return v >= 1n << 127n ? v - (1n << 128n) : v;
}

function decodePool(b) {
  return {
    feeTierIndexSeed: Uint8Array.from([b[43], b[44]]),
    tickSpacing: b.readUInt16LE(41),
    feeRate: b.readUInt16LE(45),
    protocolFeeRate: b.readUInt16LE(47),
    liquidity: u128(b, 49),
    sqrtPrice: u128(b, 65),
    tickCurrentIndex: b.readInt32LE(81),
    feeGrowthGlobalA: 0n,
    feeGrowthGlobalB: 0n,
    rewardLastUpdatedTimestamp: 0n,
    rewardInfos: [0, 1, 2].map(() => ({ emissionsPerSecondX64: 0n, growthGlobalX64: 0n })),
  };
}

function tickFacade(initialized, liquidityNet) {
  return {
    initialized,
    liquidityNet,
    liquidityGross: initialized ? 1n : 0n,
    feeGrowthOutsideA: 0n,
    feeGrowthOutsideB: 0n,
    rewardGrowthsOutside: [0n, 0n, 0n],
  };
}

function decodeTickArray(b) {
  const tag = b.subarray(0, 8).toString("hex");
  const startTickIndex = b.readInt32LE(8);
  const ticks = [];
  if (tag === "4561bdbe6e0742bb") {
    for (let i = 0; i < TICKS; i++) {
      const base = 12 + i * 113;
      ticks.push(tickFacade(b[base] !== 0, i128(b, base + 1)));
    }
  } else if (tag === "11d8f68ee1c7da38") {
    let p = 60;
    for (let i = 0; i < TICKS; i++) {
      if (b[p] === 0) {
        ticks.push(tickFacade(false, 0n));
        p += 1;
      } else {
        ticks.push(tickFacade(true, i128(b, p + 1)));
        p += 113;
      }
    }
  } else {
    throw new Error(`unknown tick array tag ${tag}`);
  }
  return { startTickIndex, ticks };
}

function decodeOracle(b) {
  return {
    tradeEnableTimestamp: b.readBigUInt64LE(40),
    adaptiveFeeConstants: {
      filterPeriod: b.readUInt16LE(48),
      decayPeriod: b.readUInt16LE(50),
      reductionFactor: b.readUInt16LE(52),
      adaptiveFeeControlFactor: b.readUInt32LE(54),
      maxVolatilityAccumulator: b.readUInt32LE(58),
      tickGroupSize: b.readUInt16LE(62),
      majorSwapThresholdTicks: b.readUInt16LE(64),
    },
    adaptiveFeeVariables: {
      lastReferenceUpdateTimestamp: b.readBigInt64LE(82),
      lastMajorSwapTimestamp: b.readBigInt64LE(90),
      volatilityReference: b.readUInt32LE(98),
      tickGroupIndexReference: b.readInt32LE(102),
      volatilityAccumulator: b.readUInt32LE(106),
    },
  };
}

const startOf = (tick, spacing) => Math.floor(tick / (TICKS * spacing)) * (TICKS * spacing);
const file = (name, start) => `${name}-tickarray${start < 0 ? "m" : "p"}${Math.abs(start)}`;

// The arrays of a swap as the program gets them: the array of the current tick (the tick plus one spacing for B to A),
// then the next ones in the direction. Only arrays that were saved are used (the adapter reads the same ones).
function arraysFor(pool, name, aToB, saved) {
  const span = TICKS * pool.tickSpacing;
  let start = startOf(pool.tickCurrentIndex + (aToB ? 0 : pool.tickSpacing), pool.tickSpacing);
  const arrays = [];
  while (saved.has(start)) {
    arrays.push(decodeTickArray(fixture(file(name, start))));
    start += aToB ? -span : span;
  }
  return arrays;
}

function quote(pool, oracle, arrays, aToB, amount, timestamp) {
  try {
    const q = swapQuoteByInputToken(amount, aToB, 0, pool, oracle, arrays, BigInt(timestamp));
    return q.tokenEstOut;
  } catch (e) {
    if (process.env.DEBUG_VECTORS) console.error(String(e));
    return null;
  }
}

// ticks crossed: how many initialized ticks, in the direction of the swap, change the output when they are removed.
function crossed(pool, oracle, arrays, aToB, amount, timestamp, expected) {
  let count = 0;
  for (const array of arrays) {
    array.ticks.forEach((tick, i) => {
      if (!tick.initialized) return;
      const tickIndex = array.startTickIndex + i * pool.tickSpacing;
      const inDirection = aToB ? tickIndex <= pool.tickCurrentIndex : tickIndex > pool.tickCurrentIndex;
      if (!inDirection) return;
      const saved = tick.liquidityNet;
      tick.liquidityNet = 0n;
      const changed = quote(pool, oracle, arrays, aToB, amount, timestamp);
      tick.liquidityNet = saved;
      if (changed !== expected) count++;
    });
  }
  return count;
}

const pools = [
  {
    name: "sol-usdc-ts4",
    saved: new Set([-22528, -22880, -23232, -23584, -23936, -24288, -24640, -24992, -25344]),
    oracle: null,
    cases: [
      [true, [1n, 7n, 1000n, 1_000_000n, 100_000_000n, 10_000_000_000n, 300_000_000_000n, 1_000_000_000_000n, 3_000_000_000_000n, 1_000_000_000_000_000n]],
      [false, [1n, 5n, 1000n, 1_000_000n, 100_000_000n, 10_000_000_000n, 100_000_000_000n, 1_000_000_000_000n, 1_000_000_000_000_000n]],
    ],
    timestamps: [0],
  },
  {
    name: "adaptive-ts1",
    saved: new Set([-13464, -13376, -13288]),
    oracle: decodeOracle(fixture("adaptive-ts1-oracle")),
    cases: [
      [true, [1n, 1000n, 5000n, 1_000_000n]],
      [false, [1n, 1000n, 1_000_000_000n, 1_000_000_000_000n, 1_000_000_000_000_000n, 100_000_000_000_000_000n, 1_000_000_000_000_000_000n]],
    ],
    // after the last update: inside the filter period, in the decay period, after the decay period, after the age limit
    timestamps: [1759761200, 1759761290, 1759762190, 1759766000],
  },
];

console.log("pool,direction,amountIn,timestamp,amountOut,ticksCrossed");
for (const p of pools) {
  const pool = decodePool(fixture(`${p.name}-pool`));
  for (const [aToB, amounts] of p.cases) {
    const arrays = arraysFor(pool, p.name, aToB, p.saved);
    for (const timestamp of p.timestamps) {
      const list = amounts;
      for (const amount of list) {
        const out = quote(pool, p.oracle, arrays, aToB, amount, timestamp);
        const crossedTicks = out === null ? "" : crossed(pool, p.oracle, arrays, aToB, amount, timestamp, out);
        console.log([p.name, aToB ? "a_to_b" : "b_to_a", amount, timestamp, out === null ? "NOT_ENOUGH" : out, crossedTicks].join(","));
      }
    }
  }
}
