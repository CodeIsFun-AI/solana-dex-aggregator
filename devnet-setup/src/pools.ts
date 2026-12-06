/**
 * The Raydium pool step of a setup run (architecture.md 13.7.4, 13.7.5).
 *
 * It makes pools 1, 2, and 4 of the test set, in order, with their liquidity:
 * Raydium AMM v4 with its own OpenBook market, Raydium CPMM, and Raydium CLMM
 * with its position. What exists is skipped; the position of an existing CLMM
 * pool is made when it is missing. An existing pool or position is never
 * changed: there is no refill (PD-38).
 *
 * The result file is saved after each part that made something, so a run that
 * stops keeps what it made and a later run goes on from there. Pools 3 and 5
 * (Orca and Meteora) come in later tasks of the same feature.
 */

import { isAddress } from './base58.js';
import type { Chain, MadePool, PoolToken, RaydiumPoolNumber } from './chain.js';
import { ChainError } from './errors.js';
import { POOL_PLANS, TEST_TOKEN_DECIMALS, type PoolPlan } from './plan.js';
import { hasPool, type PoolRecord, type SetRecord } from './result-file.js';

/** The pool numbers this task makes (13.7.4, SOLANADEXA-94). */
const RAYDIUM_POOL_NUMBERS: readonly RaydiumPoolNumber[] = [1, 2, 4];

/** The CLMM pool number, whose position is a separate account (13.7.4). */
const CLMM_POOL_NUMBER = 4;

/** What the pool step needs from the run. */
export interface PoolStepDeps {
  readonly chain: Chain;
  /** Saves the pool record after each part that made something (13.7.5). */
  readonly save: (record: PoolRecord) => void;
}

/**
 * Makes the missing Raydium pools of the set, in the plan order, and returns
 * the set with the records it made.
 *
 * @throws {ChainError} a chain call failed.
 */
export async function makeMissingPools(set: SetRecord, deps: PoolStepDeps): Promise<SetRecord> {
  let current = set;

  const save = (record: PoolRecord): void => {
    const pools = current.pools.filter((pool) => pool.number !== record.number);
    current = { ...current, pools: [...pools, record] };
    deps.save(record);
  };

  for (const plan of POOL_PLANS) {
    if (!isRaydiumPool(plan.number)) {
      continue;
    }

    const record = current.pools.find((pool) => pool.number === plan.number) ?? null;
    if (record !== null && hasPool(current, plan.number)) {
      continue;
    }

    // An existing CLMM pool whose position is missing gets the position. The
    // pool itself is not changed (13.7.5, PD-38).
    if (
      record !== null &&
      isAddress(record.address) &&
      plan.number === CLMM_POOL_NUMBER &&
      !record.accounts.some((account) => account.name === 'position')
    ) {
      const position = await deps.chain.openClmmPosition(record.address);
      save({ ...record, accounts: [...record.accounts, position] });
      continue;
    }

    // A record with an address but without every extra account of its pool
    // cannot be completed without changing the pool, so it is left as it is.
    if (record !== null && isAddress(record.address)) {
      continue;
    }

    const tokens = poolTokens(current, plan);
    const made = await deps.chain.createRaydiumPool(plan.number, tokens);
    const madeRecord = recordOf(plan, made);
    save(madeRecord);

    // The CLMM position is a second account of the pool (13.7.4).
    if (plan.number === CLMM_POOL_NUMBER) {
      const position = await deps.chain.openClmmPosition(made.address);
      save({ ...madeRecord, accounts: [position] });
    }
  }

  return current;
}

/** True when this task makes the pool. */
function isRaydiumPool(number: number): number is RaydiumPoolNumber {
  return (RAYDIUM_POOL_NUMBERS as readonly number[]).includes(number);
}

/** The two tokens of the pool, from the token records of the set. */
function poolTokens(set: SetRecord, plan: PoolPlan): readonly [PoolToken, PoolToken] {
  const tokens = plan.symbols.map((symbol): PoolToken => {
    const record = set.tokens.find((token) => token.symbol === symbol);
    if (record === undefined) {
      throw new ChainError(
        `The ${symbol} token record is missing, so pool ${plan.number} cannot be made.`,
        'createRaydiumPool',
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
