/**
 * The plan of one test set (architecture.md 13.7.4) and the cost of each part
 * (13.7.6).
 *
 * The token and pool lists are data: the same set for every run. A run compares
 * them with the result file to find what is missing.
 */

import type { DexName } from './programs.js';

/** The symbols of the six test tokens (13.7.4, PD-34). */
export const TEST_TOKEN_SYMBOLS = ['TST1', 'TST2', 'TST3', 'TST4', 'TST5', 'TST6'] as const;

/** A symbol of a test token. */
export type TestTokenSymbol = (typeof TEST_TOKEN_SYMBOLS)[number];

/** The anchor token of a test set (13.7.4). */
export const ANCHOR_SYMBOL: TestTokenSymbol = 'TST3';

/** A test token mints with 6 decimals (13.7.4). */
export const TEST_TOKEN_DECIMALS = 6;

/** The supply of each test token: 1,000,000,000 tokens, in base units (13.7.4). */
export const TEST_TOKEN_SUPPLY = 1_000_000_000n * 10n ** BigInt(TEST_TOKEN_DECIMALS);

/** The metadata name of a test token: `DEXAGG Test Token N` (13.7.4). */
export function tokenName(symbol: TestTokenSymbol): string {
  return `DEXAGG Test Token ${TEST_TOKEN_SYMBOLS.indexOf(symbol) + 1}`;
}

/** The names of the extra accounts a pool needs beside its pool account. */
export type PoolAccountName = 'market' | 'position';

/** One test pool of the chain. */
export interface PoolPlan {
  readonly number: number;
  readonly dex: DexName;
  readonly symbols: readonly [TestTokenSymbol, TestTokenSymbol];
  /** The extra accounts the pool needs, beside its pool account (13.7.5). */
  readonly accounts: readonly PoolAccountName[];
}

/** The liquidity of each pool: about 1,000,000 of both tokens, in base units (13.7.4). */
export const POOL_LIQUIDITY_BASE_UNITS = 1_000_000_000_000n;

/** The position ticks of the Raydium CLMM pool 4 (13.7.4). */
export const CLMM_POSITION_TICKS = { lower: -1_200, upper: 1_200 } as const;

/** The five test pools, in one chain TST1–TST2–…–TST6 (13.7.4). */
export const POOL_PLANS: readonly PoolPlan[] = [
  { number: 1, dex: 'Raydium AMM v4', symbols: ['TST1', 'TST2'], accounts: ['market'] },
  { number: 2, dex: 'Raydium CPMM', symbols: ['TST2', 'TST3'], accounts: [] },
  { number: 3, dex: 'Orca Whirlpools', symbols: ['TST3', 'TST4'], accounts: ['position'] },
  { number: 4, dex: 'Raydium CLMM', symbols: ['TST4', 'TST5'], accounts: ['position'] },
  { number: 5, dex: 'Meteora DLMM', symbols: ['TST5', 'TST6'], accounts: ['position'] },
];

const LAMPORTS_PER_HUNDREDTH = 10_000_000n;

function solLamports(hundredths: bigint): bigint {
  return hundredths * LAMPORTS_PER_HUNDREDTH;
}

/** One test token with its metadata and supply: 0.14 SOL (13.7.6). */
export const TOKEN_COST_LAMPORTS = solLamports(14n);

/** The cost of each pool, in lamports, by pool number (13.7.6). */
export const POOL_COSTS_LAMPORTS: ReadonlyMap<number, bigint> = new Map([
  [1, solLamports(32n)],
  [2, solLamports(19n)],
  [3, solLamports(2n)],
  [4, solLamports(17n)],
  [5, solLamports(18n)],
]);

/** The stock of one wallet: 0.02 SOL (13.7.6). */
export const STOCK_COST_LAMPORTS = solLamports(2n);

/** A run needs this much above the cost of what is missing (13.7.6). */
export const SPARE_LAMPORTS = solLamports(1n);

/** 1 SOL in lamports. */
export const LAMPORTS_PER_SOL = 1_000_000_000n;

/** The SOL text of an amount in lamports, with 9 decimals. */
export function formatSol(lamports: bigint): string {
  const whole = lamports / LAMPORTS_PER_SOL;
  const fraction = lamports % LAMPORTS_PER_SOL;
  return `${whole}.${fraction.toString().padStart(9, '0')}`;
}