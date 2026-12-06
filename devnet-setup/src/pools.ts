/**
 * The Orca and Meteora pool step of a setup run (architecture.md 13.7.4,
 * 13.7.5).
 *
 * It makes pools 3 and 5 of the test set, in order, with their liquidity:
 * the Orca Whirlpool (with its tick arrays and position) and the Meteora DLMM
 * pair (with its position). What exists is skipped; the position of an
 * existing pool is made when it is missing. An existing pool or position is
 * never changed: there is no refill (PD-38).
 *
 * The result file is saved after each part that made something, so a run that
 * stops keeps what it made and a later run goes on from there.
 */

import { isAddress } from './base58.js';
import type { Chain, MadePool, PoolToken } from './chain.js';
import { ChainError } from './errors.js';
import { POOL_PLANS, TEST_TOKEN_DECIMALS, type PoolPlan } from './plan.js';
import { hasPool, type PoolRecord, type SetRecord } from './result-file.js';

/** The Orca and Meteora pool numbers this task makes (13.7.4, SOLANADEXA-95). */
const ORCA_METEORA_POOL_NUMBERS: readonly number[] = [3, 5];

/** The Orca Whirlpool pool number. */
const ORCA_POOL_NUMBER = 3;

/** What the pool step needs from the run. */
export interface PoolStepDeps {
  readonly chain: Chain;
  /** Saves the pool record after each part that made something (13.7.5). */
  readonly save: (record: PoolRecord) => void;
}

/**
 * Makes the missing Orca and Meteora pools of the set, in the plan order, and
 * returns the set with the records it made.
 *
 * @throws {ChainError} a chain call failed, or a pool has no token record.
 */
export async function makeMissingPools(set: SetRecord, deps: PoolStepDeps): Promise<SetRecord> {
  let current = set;

  const save = (record: PoolRecord): void => {
    const pools = current.pools.filter((pool) => pool.number !== record.number);
    current = { ...current, pools: [...pools, record] };
    deps.save(record);
  };

  for (const plan of POOL_PLANS) {
    if (!isOrcaOrMeteoraPool(plan.number)) {
      continue;
    }

    const record = current.pools.find((pool) => pool.number === plan.number) ?? null;
    if (record !== null && hasPool(current, plan.number)) {
      continue;
    }

    // An existing pool whose position is missing gets the position. The pool
    // itself is not changed (13.7.5, PD-38).
    if (record !== null && isAddress(record.address) && !hasPosition(record)) {
      const position = await openPosition(deps.chain, plan, record.address);
      save({ ...record, accounts: [...record.accounts, position] });
      continue;
    }

    // A record with every account but a broken address cannot be completed
    // without changing the pool, so it is left as it is.
    if (record !== null && isAddress(record.address)) {
      continue;
    }

    const tokens = poolTokens(current, plan);
    const made = await createPool(deps.chain, plan, tokens);
    const madeRecord = recordOf(plan, made);
    save(madeRecord);

    // The position is a second account of the pool (13.7.4).
    const position = await openPosition(deps.chain, plan, made.address);
    save({ ...madeRecord, accounts: [position] });
  }

  return current;
}

/** True when this task makes the pool. */
function isOrcaOrMeteoraPool(number: number): boolean {
  return ORCA_METEORA_POOL_NUMBERS.includes(number);
}

/** True when the record holds the position of its pool. */
function hasPosition(record: PoolRecord | null): boolean {
  return record !== null && record.accounts.some((account) => account.name === 'position' && isAddress(account.address));
}

/** Makes one pool of this task on the chain. */
async function createPool(
  chain: Chain,
  plan: PoolPlan,
  tokens: readonly [PoolToken, PoolToken],
): Promise<MadePool> {
  return plan.number === ORCA_POOL_NUMBER
    ? chain.createOrcaPool(tokens)
    : chain.createMeteoraPool(tokens);
}

/** Opens the test position of one pool of this task on the chain. */
async function openPosition(
  chain: Chain,
  plan: PoolPlan,
  poolAddress: string,
): Promise<PoolRecord['accounts'][number]> {
  return plan.number === ORCA_POOL_NUMBER
    ? chain.openOrcaPosition(poolAddress)
    : chain.openMeteoraPosition(poolAddress);
}

/** The two tokens of the pool, from the token records of the set. */
function poolTokens(set: SetRecord, plan: PoolPlan): readonly [PoolToken, PoolToken] {
  const tokens = plan.symbols.map((symbol): PoolToken => {
    const record = set.tokens.find((token) => token.symbol === symbol);
    if (record === undefined) {
      throw new ChainError(
        `The ${symbol} token record is missing, so pool ${plan.number} cannot be made.`,
        'createPool',
      );
    }
    return { address: record.mint, decimals: TEST_TOKEN_DECIMALS };
  });
  return [tokens[0] as PoolToken, tokens[1] as PoolToken];
}

/** The saved record of a pool the chain just made. */
function recordOf(plan: PoolPlan, made: MadePool): PoolRecord {
  return {
    number: plan.number,
    dex: plan.dex,
    symbolA: plan.symbols[0],
    symbolB: plan.symbols[1],
    address: made.address,
    accounts: made.accounts.map((account) => ({ ...account })),
  };
}