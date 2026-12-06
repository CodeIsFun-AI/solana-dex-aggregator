/**
 * The Meteora DLMM pool of the test set (architecture.md 13.7.4).
 *
 * This module is the inside of the chain module for Meteora: only
 * `src/chain.ts` uses it. It builds the pair and its position with the Meteora
 * SDK and hands every transaction to the one send function of the chain, which
 * checks the run's lock (13.7.2, 13.7.3). It never sends a transaction itself.
 *
 * The setup follows `research/SOLANADEXA-24-findings.md`: the devnet preset of
 * bin step 10 (a 10 % fee, PD-37), the pair at bin 0 (price 1), and a position
 * over bins -30 to 30 with the spot shape.
 */

import { createRequire } from 'node:module';

import { Connection, Keypair, PublicKey, type Signer, type Transaction } from '@solana/web3.js';
import BN from 'bn.js';

import type { MadePool, MadePoolAccount, PoolToken } from './chain.js';
import { POOL_LIQUIDITY_BASE_UNITS } from './plan.js';
import { DEVNET_DEX_PROGRAMS } from './programs.js';

/** The devnet DLMM preset of bin step 10 and a 10 % fee (research 4, PD-37). */
export const METEORA_DEVNET_PRESET = '4vP4DFDJLRz85NBCfJALYPNdieWwzQSstrUuTms1gekn';

/** The active bin of the pair: bin 0 is price 1 (13.7.4). */
export const METEORA_ACTIVE_BIN = 0;

/** The position bins of pool 5: -30 to 30 around the active bin (13.7.4). */
export const METEORA_POSITION_BINS = { below: 30, above: 30 } as const;

/** The liquidity of the position, in base units (13.7.4). */
const LIQUIDITY = new BN(POOL_LIQUIDITY_BASE_UNITS.toString());

/** The Meteora devnet program address (13.2). */
const PROGRAM = new PublicKey(DEVNET_DEX_PROGRAMS['Meteora DLMM']);

/** The options the Meteora SDK needs for the devnet cluster. */
const DEVNET = { cluster: 'devnet', programId: PROGRAM } as const;

/** The part of a DLMM pair this module uses. */
export interface MeteoraPair {
  getActiveBin(): Promise<{ binId: number }>;
  initializePositionAndAddLiquidityByStrategy(params: {
    positionPubKey: PublicKey;
    user: PublicKey;
    totalXAmount: BN;
    totalYAmount: BN;
    strategy: { minBinId: number; maxBinId: number; strategyType: number };
  }): Promise<Transaction | Transaction[]>;
}

/** The part of the Meteora SDK class this module uses. */
interface MeteoraSdk {
  StrategyType: { readonly Spot: number };
  deriveLbPairWithPresetParamWithIndexKey(
    presetParameter: PublicKey,
    tokenX: PublicKey,
    tokenY: PublicKey,
    programId: PublicKey,
  ): [PublicKey, number];
  create(connection: Connection, pair: PublicKey, opt: typeof DEVNET): Promise<MeteoraPair>;
  createLbPair2(
    connection: Connection,
    funder: PublicKey,
    tokenX: PublicKey,
    tokenY: PublicKey,
    presetParameter: PublicKey,
    activeId: BN,
    opt: typeof DEVNET,
  ): Promise<Transaction>;
}

/**
 * The Meteora SDK.
 *
 * The package's ES-module build imports a CommonJS folder of its anchor
 * dependency, which Node cannot load as a module (a directory import). Its
 * CommonJS build works, so this module reads it with `require`. The few
 * methods and values this module uses are typed above.
 */
const require = createRequire(import.meta.url);
const DLMM = require('@meteora-ag/dlmm') as MeteoraSdk;

/** Puts one transaction the SDK built into the chain's one send function. */
export type MeteoraSender = (
  instructions: Transaction['instructions'],
  signers: readonly Signer[],
) => Promise<void>;

/** Loads the DLMM pair of the run's address and key, for a read. */
export async function loadMeteoraPair(connection: Connection, pairAddress: string) {
  return DLMM.create(connection, new PublicKey(pairAddress), DEVNET);
}

/**
 * The address of the pair of these two mints on the devnet preset.
 *
 * The pair account is a PDA of the preset and the two mints in the SDK's
 * order, so a pair that landed but whose record was not saved yet is found
 * again by this address (13.7.5).
 */
export function meteoraPairAddress([a, b]: readonly [PoolToken, PoolToken]): string {
  const [pair] = DLMM.deriveLbPairWithPresetParamWithIndexKey(
    new PublicKey(METEORA_DEVNET_PRESET),
    new PublicKey(a.address),
    new PublicKey(b.address),
    PROGRAM,
  );
  return pair.toBase58();
}

/**
 * Makes the DLMM pair of pool 5 on the devnet preset, at bin 0 (price 1)
 * (13.7.4).
 */
export async function createMeteoraPool(
  connection: Connection,
  owner: Keypair,
  [a, b]: readonly [PoolToken, PoolToken],
  send: MeteoraSender,
): Promise<MadePool> {
  const pair = meteoraPairAddress([a, b]);
  const transaction = await DLMM.createLbPair2(
    connection,
    owner.publicKey,
    new PublicKey(a.address),
    new PublicKey(b.address),
    new PublicKey(METEORA_DEVNET_PRESET),
    new BN(METEORA_ACTIVE_BIN),
    DEVNET,
  );
  await send(transaction.instructions, []);
  return { address: pair, accounts: [] };
}

/**
 * Opens the test position of the pair (bins -30 to 30 around the active bin,
 * spot shape) with about 1,000,000 of each token. A pair that was made before
 * gets its missing position; the pair itself is not changed (13.7.5, PD-38).
 */
export async function openMeteoraPosition(
  connection: Connection,
  owner: Keypair,
  poolAddress: string,
  send: MeteoraSender,
): Promise<MadePoolAccount> {
  const pool = await loadMeteoraPair(connection, poolAddress);
  const active = await pool.getActiveBin();
  const position = Keypair.generate();

  const transaction = await pool.initializePositionAndAddLiquidityByStrategy({
    positionPubKey: position.publicKey,
    user: owner.publicKey,
    totalXAmount: LIQUIDITY,
    totalYAmount: LIQUIDITY,
    strategy: {
      minBinId: active.binId - METEORA_POSITION_BINS.below,
      maxBinId: active.binId + METEORA_POSITION_BINS.above,
      strategyType: DLMM.StrategyType.Spot,
    },
  });

  // The SDK may split the position over more than one transaction; every one
  // of them goes through the chain's one send function.
  const transactions = Array.isArray(transaction) ? transaction : [transaction];
  for (const one of transactions) {
    await send(one.instructions, [position]);
  }

  return {
    name: 'position',
    address: position.publicKey.toBase58(),
    program: PROGRAM.toBase58(),
  };
}