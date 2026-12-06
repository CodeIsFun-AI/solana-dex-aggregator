/**
 * The Orca Whirlpools pool of the test set (architecture.md 13.7.4).
 *
 * This module is the inside of the chain module for Orca: only `src/chain.ts`
 * uses it. It builds the pool, its tick arrays, and its position with the Orca
 * SDK and hands every transaction to the one send function of the chain, which
 * checks the run's lock (13.7.2, 13.7.3). It never sends a transaction itself.
 *
 * The setup follows `research/SOLANADEXA-24-findings.md`: Orca's devnet
 * `WhirlpoolsConfig`, tick spacing 64, position ticks -5,632 to 5,632, and the
 * `...UsingPriceDeviation` quote with 1 % (section 6.2: the plain quote failed
 * with `PriceSlippageOutOfBounds`).
 */

import { Wallet } from '@coral-xyz/anchor';
import { Percentage } from '@orca-so/common-sdk';
import {
  IGNORE_CACHE,
  ORCA_WHIRLPOOL_PROGRAM_ID,
  PDAUtil,
  PoolUtil,
  TokenExtensionUtil,
  WhirlpoolContext,
  buildWhirlpoolClient,
  increaseLiquidityQuoteByInputTokenWithParamsUsingPriceDeviation,
  type Whirlpool,
  type WhirlpoolClient,
} from '@orca-so/whirlpools-sdk';
import { Connection, Keypair, PublicKey, VersionedTransaction, type Signer } from '@solana/web3.js';
import BN from 'bn.js';

import type { MadePool, MadePoolAccount, PoolToken } from './chain.js';
import { POOL_LIQUIDITY_BASE_UNITS } from './plan.js';
import type { TransactionBuilder } from '@orca-so/common-sdk';

/** Orca's devnet `WhirlpoolsConfig` (research 4, 13.7.4). */
export const ORCA_DEVNET_CONFIG = 'FcrweFY1G9HJAHG5inkGB6pKg1HZ6x9UC2WioAfWrGkR';

/** The tick spacing of pool 3 (13.7.4). */
export const ORCA_TICK_SPACING = 64;

/**
 * The ticks of the position of pool 3: -5,632 to 5,632 (13.7.4).
 * One tick array holds 88 ticks of the spacing, so the arrays start at
 * multiples of 88 × 64 = 5,632.
 */
export const ORCA_POSITION_TICKS = { lower: -5_632, upper: 5_632 } as const;

/** The ticks one tick array holds: 88 × the tick spacing. */
const TICK_ARRAY_SPAN = 88 * ORCA_TICK_SPACING;

/** The price deviation of the Orca quote: 1 % (research 6.2). */
const PRICE_DEVIATION = Percentage.fromFraction(1, 100);

/** Puts one transaction the SDK built into the chain's one send function. */
export type OrcaSender = (transaction: VersionedTransaction, signers: readonly Signer[]) => Promise<void>;

/** The liquidity of the position, in base units (13.7.4). */
const LIQUIDITY = new BN(POOL_LIQUIDITY_BASE_UNITS.toString());

/** Loads the Orca SDK for the devnet cluster and the run's key. */
export function loadOrca(connection: Connection, owner: Keypair): WhirlpoolClient {
  const context = WhirlpoolContext.from(connection, new Wallet(owner));
  return buildWhirlpoolClient(context);
}

/**
 * The addresses of the pool of these two mints, for both mint orders.
 *
 * The pool account is a PDA of the program, the config, the two mints, and the
 * tick spacing. Orca needs the mints in its canonical order (sorted by the
 * bytes of the mint address), so a pool that landed but was not saved yet is
 * found again by one of these two addresses (13.7.5).
 */
export function orcaPoolAddresses([a, b]: readonly [PoolToken, PoolToken]): string[] {
  const [first, second] = PoolUtil.orderMints(new PublicKey(a.address), new PublicKey(b.address));
  return [
    whirlpoolAddress(new PublicKey(first), new PublicKey(second)).toBase58(),
    whirlpoolAddress(new PublicKey(second), new PublicKey(first)).toBase58(),
  ];
}

/**
 * Makes the Whirlpool of pool 3 at price 1 with the devnet config and tick
 * spacing 64 (13.7.4).
 */
export async function createOrcaPool(
  client: WhirlpoolClient,
  [a, b]: readonly [PoolToken, PoolToken],
  send: OrcaSender,
): Promise<MadePool> {
  const [first, second] = PoolUtil.orderMints(new PublicKey(a.address), new PublicKey(b.address));
  const mintA = new PublicKey(first);
  const mintB = new PublicKey(second);
  // Price 1 is tick 0: the price of a tick is 1.0001^tick times the decimals
  // ratio, and both test tokens have 6 decimals.
  const initialTick = 0;

  const { poolKey, tx } = await client.createPool(
    ORCA_DEVNET_CONFIG,
    mintA,
    mintB,
    ORCA_TICK_SPACING,
    initialTick,
    client.getContext().wallet.publicKey,
  );
  await sendBuilder(tx, send);

  return { address: poolKey.toBase58(), accounts: [] };
}

/**
 * Opens the test position of the Whirlpool (ticks -5,632 to 5,632) with about
 * 1,000,000 of each token, after making the tick arrays the position needs.
 * A pool that was made before gets its missing position; the pool itself is
 * not changed (13.7.5, PD-38).
 */
export async function openOrcaPosition(
  client: WhirlpoolClient,
  poolAddress: string,
  send: OrcaSender,
): Promise<MadePoolAccount> {
  let pool = await client.getPool(poolAddress, IGNORE_CACHE);

  // The position needs the tick arrays of its range. A run that stopped after
  // some of them keeps them: the call makes only the missing ones (13.7.5).
  const ticks = [
    ORCA_POSITION_TICKS.lower - TICK_ARRAY_SPAN,
    ORCA_POSITION_TICKS.lower,
    0,
    ORCA_POSITION_TICKS.upper,
  ];
  const arrays = await pool.initTickArrayForTicks(ticks, client.getContext().wallet.publicKey);
  if (arrays !== null) {
    await sendBuilder(arrays, send);
  }
  pool = await client.getPool(poolAddress, IGNORE_CACHE);

  const data = pool.getData();
  const quote = increaseLiquidityQuoteByInputTokenWithParamsUsingPriceDeviation(
    {
      inputTokenMint: data.tokenMintA,
      inputTokenAmount: LIQUIDITY,
      tokenMintA: data.tokenMintA,
      tokenMintB: data.tokenMintB,
      tickCurrentIndex: data.tickCurrentIndex,
      sqrtPrice: data.sqrtPrice,
      tickLowerIndex: ORCA_POSITION_TICKS.lower,
      tickUpperIndex: ORCA_POSITION_TICKS.upper,
      tokenExtensionCtx: await TokenExtensionUtil.buildTokenExtensionContext(
        client.getContext().fetcher,
        data,
        IGNORE_CACHE,
      ),
      slippageTolerance: PRICE_DEVIATION,
    },
    PRICE_DEVIATION,
  );

  const { positionMint, tx } = await pool.openPosition(
    ORCA_POSITION_TICKS.lower,
    ORCA_POSITION_TICKS.upper,
    quote,
  );
  await sendBuilder(tx, send);

  return {
    name: 'position',
    address: PDAUtil.getPosition(ORCA_WHIRLPOOL_PROGRAM_ID, positionMint).publicKey.toBase58(),
    program: ORCA_WHIRLPOOL_PROGRAM_ID.toBase58(),
  };
}

/** The pool account of a mint pair in Orca's canonical order. */
function whirlpoolAddress(mintA: PublicKey, mintB: PublicKey): PublicKey {
  return PDAUtil.getWhirlpool(
    ORCA_WHIRLPOOL_PROGRAM_ID,
    new PublicKey(ORCA_DEVNET_CONFIG),
    mintA,
    mintB,
    ORCA_TICK_SPACING,
  ).publicKey;
}

/**
 * Builds one Orca transaction as version 0 and sends it through the chain's
 * one send function (13.7.3). The builder's own send call is never used.
 */
async function sendBuilder(builder: TransactionBuilder, send: OrcaSender): Promise<void> {
  const payload = await builder.build({
    maxSupportedTransactionVersion: 0,
    blockhashCommitment: 'confirmed',
  });
  const transaction = payload.transaction;
  if (!(transaction instanceof VersionedTransaction)) {
    throw new Error('The Orca SDK built a transaction that is not version 0.');
  }
  await send(transaction, payload.signers);
}