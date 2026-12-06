/**
 * The three Raydium pools of the test set (architecture.md 13.7.4).
 *
 * This module is the inside of the chain module for Raydium: only
 * `src/chain.ts` uses it. It builds each pool with the Raydium SDK and sends
 * its transactions through the one send function of the chain, which checks the
 * run's lock (13.7.2, 13.7.3). It never sends a transaction itself.
 *
 * The devnet addresses and the setup of each pool follow
 * `research/SOLANADEXA-24-findings.md`: the devnet programs of the SDK, our own
 * OpenBook market for pool 1, `AmmConfig` index 0 for pools 2 and 4. The traps
 * of its section 6.2 stay: version 0 transactions, and the CLMM pool info read
 * with `getRpcClmmPoolInfos` (a new pool has no tick arrays yet).
 */

import {
  DEVNET_PROGRAM_ID,
  Raydium,
  TxVersion,
  getCpmmPdaPoolId,
  type ApiCpmmConfigInfo,
  type ApiV3Token,
  type ClmmConfigInfo,
  type ClmmKeys,
} from '@raydium-io/raydium-sdk-v2';
import { TOKEN_PROGRAM_ID } from '@solana/spl-token';
import { Connection, Keypair, PublicKey, type Signer, type VersionedTransaction } from '@solana/web3.js';
import BN from 'bn.js';
import { Decimal } from 'decimal.js';

import type { MadePool, MadePoolAccount, PoolToken } from './chain.js';
import { CLMM_POSITION_TICKS, POOL_LIQUIDITY_BASE_UNITS, TEST_TOKEN_DECIMALS } from './plan.js';
import { DEVNET_OPENBOOK_PROGRAM } from './programs.js';

/** The Raydium SDK client of a run. */
export type RaydiumClient = Raydium;

/** Sends one transaction the SDK built, through the chain's one send function. */
export type PreparedSender = (
  transaction: VersionedTransaction,
  signers: readonly Signer[],
) => Promise<void>;

/** The two mints of one pool, in the plan order of 13.7.4. */
type PoolTokens = readonly [PoolToken, PoolToken];

/** The liquidity of each pool: about 1,000,000 of both tokens (13.7.4). */
const LIQUIDITY = new BN(POOL_LIQUIDITY_BASE_UNITS.toString());

/** The CLMM position of pool 4: ticks -1,200 to 1,200 (13.7.4). */
const POSITION_LOWER = CLMM_POSITION_TICKS.lower;
const POSITION_UPPER = CLMM_POSITION_TICKS.upper;

/** Loads the Raydium SDK for the devnet cluster and the run's key. */
export async function loadRaydium(connection: Connection, owner: Keypair): Promise<RaydiumClient> {
  return Raydium.load({
    connection,
    owner,
    cluster: 'devnet',
    disableLoadToken: true,
    disableFeatureCheck: true,
    blockhashCommitment: 'confirmed',
  });
}

/**
 * Makes the OpenBook market of pool 1 and then the AMM v4 pool with its
 * liquidity. The market is a separate account, owned by the devnet OpenBook
 * program (13.7.4, 13.7.5).
 */
export async function createAmmV4Pool(
  ray: RaydiumClient,
  [base, quote]: PoolTokens,
  send: PreparedSender,
): Promise<MadePool> {
  const market = await ray.marketV2.create({
    baseInfo: { mint: new PublicKey(base.address), decimals: base.decimals },
    quoteInfo: { mint: new PublicKey(quote.address), decimals: quote.decimals },
    lotSize: 1,
    tickSize: 0.000001,
    dexProgramId: DEVNET_PROGRAM_ID.OPEN_BOOK_PROGRAM,
    lowestFeeMarket: true,
    txVersion: TxVersion.V0,
  });
  for (let index = 0; index < market.transactions.length; index += 1) {
    const transaction = market.transactions[index];
    if (transaction === undefined) {
      throw new Error(`The OpenBook market has no transaction ${index + 1}.`);
    }
    await send(transaction, market.signers[index] ?? []);
  }
  const marketId = market.extInfo.address.marketId;

  const pool = await ray.liquidity.createPoolV4({
    programId: DEVNET_PROGRAM_ID.AMM_V4,
    marketInfo: { marketId, programId: DEVNET_PROGRAM_ID.OPEN_BOOK_PROGRAM },
    baseMintInfo: { mint: new PublicKey(base.address), decimals: base.decimals },
    quoteMintInfo: { mint: new PublicKey(quote.address), decimals: quote.decimals },
    baseAmount: LIQUIDITY,
    quoteAmount: LIQUIDITY,
    startTime: new BN(0),
    ownerInfo: { useSOLBalance: true },
    associatedOnly: false,
    txVersion: TxVersion.V0,
    feeDestinationId: DEVNET_PROGRAM_ID.FEE_DESTINATION_ID,
  });
  await send(pool.transaction, pool.signers);

  return {
    address: pool.extInfo.address.ammId.toBase58(),
    accounts: [
      { name: 'market', address: marketId.toBase58(), program: DEVNET_OPENBOOK_PROGRAM },
    ],
  };
}

/**
 * The addresses of the CPMM pool of these two mints, for both mint orders.
 *
 * The CPMM pool account is a PDA of the program, config, and mints, so its
 * address is known before it exists. A run that stopped after its transaction
 * and before it saved the record finds the pool again by these addresses
 * (13.7.5). The two orders cover the SDK's sort of the mints.
 */
export async function cpmmPoolAddresses(ray: RaydiumClient, [a, b]: PoolTokens): Promise<string[]> {
  const config = await cpmmConfigIndexZero(ray);
  const program = DEVNET_PROGRAM_ID.CREATE_CPMM_POOL_PROGRAM;
  const configId = new PublicKey(config.id);
  return [
    getCpmmPdaPoolId(program, configId, new PublicKey(a.address), new PublicKey(b.address)).publicKey.toBase58(),
    getCpmmPdaPoolId(program, configId, new PublicKey(b.address), new PublicKey(a.address)).publicKey.toBase58(),
  ];
}

/** Makes the CPMM pool of pool 2 with its liquidity, on `AmmConfig` index 0. */
export async function createCpmmPool(
  ray: RaydiumClient,
  [a, b]: PoolTokens,
  send: PreparedSender,
): Promise<MadePool> {
  const feeConfig = await cpmmConfigIndexZero(ray);
  const pool = await ray.cpmm.createPool({
    programId: DEVNET_PROGRAM_ID.CREATE_CPMM_POOL_PROGRAM,
    poolFeeAccount: DEVNET_PROGRAM_ID.CREATE_CPMM_POOL_FEE_ACC,
    mintA: awaitToken(a),
    mintB: awaitToken(b),
    mintAAmount: LIQUIDITY,
    mintBAmount: LIQUIDITY,
    startTime: new BN(0),
    feeConfig,
    associatedOnly: false,
    ownerInfo: { useSOLBalance: true },
    txVersion: TxVersion.V0,
  });
  await send(pool.transaction, pool.signers);

  return { address: pool.extInfo.address.poolId.toBase58(), accounts: [] };
}

/** Makes the CLMM pool of pool 4 at price 1, on `AmmConfig` index 0 (tick spacing 60). */
export async function createClmmPool(
  ray: RaydiumClient,
  [a, b]: PoolTokens,
  send: PreparedSender,
): Promise<MadePool> {
  const config = await clmmConfigIndexZero(ray);
  const pool = await ray.clmm.createPool({
    programId: DEVNET_PROGRAM_ID.CLMM_PROGRAM_ID,
    mint1: apiToken(a),
    mint2: apiToken(b),
    ammConfig: config,
    initialPrice: new Decimal(1),
    txVersion: TxVersion.V0,
  });
  await send(pool.transaction, pool.signers);

  return { address: pool.extInfo.address.id, accounts: [] };
}

/**
 * Opens the test position of the CLMM pool 4 (ticks -1,200 to 1,200) with about
 * 1,000,000 of each token. A pool that was made before gets its missing
 * position; the pool itself is not changed (13.7.5).
 */
export async function openClmmPosition(
  ray: RaydiumClient,
  poolAddress: string,
  send: PreparedSender,
): Promise<MadePoolAccount> {
  // A new CLMM pool has no tick arrays yet, so the pool info is read with this
  // call; `getPoolInfoFromRpc` fails on it (research 6.2).
  const pools = await ray.clmm.getRpcClmmPoolInfos({ poolIds: [poolAddress] });
  const raw = pools[poolAddress];
  if (raw === undefined) {
    throw new Error(`The Raydium CLMM pool ${poolAddress} cannot be read.`);
  }

  const tokenProgram = TOKEN_PROGRAM_ID.toBase58();
  const poolInfo = {
    id: poolAddress,
    programId: DEVNET_PROGRAM_ID.CLMM_PROGRAM_ID.toBase58(),
    mintA: { address: raw.mintA.toBase58(), programId: tokenProgram, decimals: TEST_TOKEN_DECIMALS },
    mintB: { address: raw.mintB.toBase58(), programId: tokenProgram, decimals: TEST_TOKEN_DECIMALS },
    config: { id: raw.configId.toBase58(), tickSpacing: raw.tickSpacing },
  };
  // The SDK needs the vaults of the pool; the other keys are not needed to
  // open a position (research/SOLANADEXA-24-findings.md 5.2 and 6.2).
  const poolKeys = {
    vault: { A: raw.vaultA.toBase58(), B: raw.vaultB.toBase58() },
  } as unknown as ClmmKeys;

  const position = await ray.clmm.openPositionFromBase({
    poolInfo,
    poolKeys,
    tickLower: POSITION_LOWER,
    tickUpper: POSITION_UPPER,
    base: 'MintA',
    ownerInfo: { useSOLBalance: true },
    baseAmount: LIQUIDITY,
    otherAmountMax: LIQUIDITY.muln(2),
    txVersion: TxVersion.V0,
  });
  await send(position.transaction, position.signers);

  return {
    name: 'position',
    address: position.extInfo.personalPosition.toBase58(),
    program: DEVNET_PROGRAM_ID.CLMM_PROGRAM_ID.toBase58(),
  };
}

/** The devnet CPMM `AmmConfig` of index 0 (13.7.4). */
async function cpmmConfigIndexZero(ray: RaydiumClient): Promise<ApiCpmmConfigInfo> {
  const configs = await ray.api.getCpmmConfigs();
  const config = configs.find((candidate) => candidate.index === 0);
  if (config === undefined) {
    throw new Error('The Raydium devnet CPMM API has no AmmConfig of index 0.');
  }
  return config;
}

/** The devnet CLMM `AmmConfig` of index 0: tick spacing 60 (13.7.4). */
async function clmmConfigIndexZero(ray: RaydiumClient): Promise<ClmmConfigInfo> {
  const configs = await ray.api.getClmmConfigs();
  const config = configs.find((candidate) => candidate.index === 0);
  if (config === undefined) {
    throw new Error('The Raydium devnet CLMM API has no AmmConfig of index 0.');
  }
  return {
    ...config,
    id: new PublicKey(config.id),
    fundOwner: '',
    description: '',
  };
}

/** A test token as the SDK's pool call needs it. */
function awaitToken(token: PoolToken): Pick<ApiV3Token, 'address' | 'decimals' | 'programId'> {
  return {
    address: token.address,
    decimals: token.decimals,
    programId: TOKEN_PROGRAM_ID.toBase58(),
  };
}

/** A test token as the SDK's full token shape needs it. */
function apiToken(token: PoolToken): ApiV3Token {
  return {
    ...awaitToken(token),
    chainId: 103,
    logoURI: '',
    symbol: '',
    name: '',
    tags: [],
    extensions: {},
  };
}
