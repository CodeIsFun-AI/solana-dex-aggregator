/**
 * The frame of a setup run (architecture.md 13.7.5).
 *
 * Check the options; take the lock; read the key (or make it and stop); read the
 * result file and choose the set; check every saved account of the set on the
 * chain; list what is missing; check the balance; print; free the lock.
 *
 * The steps that make the tokens, the metadata, the supply, the pools, and the
 * stock come in later tasks of the same feature (SOLANADEXA-92 is the base).
 */

import { existsSync } from 'node:fs';
import path from 'node:path';

import type { Chain } from './chain.js';
import { ChainError, OptionError, Stop } from './errors.js';
import { makeKey, readKeyFile, writeKeyFile, type SetupKey } from './key.js';
import { LockHeldError, acquireLock, type Lock } from './lock.js';
import {
  brokenSetMessage,
  firstRunMessage,
  folderInsideRepositoryMessage,
  lockHeldMessage,
  notEnoughSolMessage,
  progressMessage,
  stepFailedMessage,
  summaryMessage,
} from './messages.js';
import { SPARE_LAMPORTS } from './plan.js';
import { parseOptions, type Options } from './options.js';
import { KEY_FILE, RESULT_FILE, ensureFolder, homeFolder, isInsideRepository, repositoryRoot } from './paths.js';
import {
  checkSavedAccounts,
  chooseSet,
  costOf,
  listMissing,
  readResultFile,
  useSaveCheck,
  withPoolRecord,
  withTokenRecord,
  writeResultFile,
} from './result-file.js';
import { makeMissingPools } from './pools.js';
import { makeMissingTokens } from './tokens.js';
import { stepStop } from './stops.js';

/** What a run needs from the outside, so tests can replace it. */
export interface RunDeps {
  readonly env: Record<string, string | undefined>;
  readonly stdout: (text: string) => void;
  readonly stderr: (text: string) => void;
  /** The current time in milliseconds since the epoch. */
  readonly now: () => number;
  /**
   * The chain of the `--rpc` address, with the key that signs its transactions
   * and the check of the run's lock, which the chain calls before each send.
   */
  readonly makeChain: (rpcUrl: string, key: SetupKey, lockCheck: () => void) => Chain;
}

/**
 * Runs the setup tool.
 *
 * @returns the exit code: 0 when the run ended as planned, 1 for every other
 * stop (13.7.1).
 */
export async function runSetup(argv: readonly string[], deps: RunDeps): Promise<number> {
  let options: Options;
  try {
    options = parseOptions(argv);
  } catch (error) {
    if (error instanceof OptionError) {
      deps.stderr(`${error.message}\n`);
      return 1;
    }
    throw error;
  }

  const folder = homeFolder(deps.env);
  if (isInsideRepository(folder)) {
    deps.stderr(`${folderInsideRepositoryMessage(folder, repositoryRoot())}\n`);
    return 1;
  }

  try {
    ensureFolder(folder);
  } catch (error) {
    deps.stderr(`The setup folder ${folder} cannot be made: ${reasonOf(error)}\n`);
    return 1;
  }

  let lock: Lock;
  try {
    lock = acquireLock(folder, deps.now);
  } catch (error) {
    if (error instanceof LockHeldError) {
      deps.stderr(`${lockHeldMessage(error.lockPath, error.lockTime)}\n`);
      return 1;
    }
    deps.stderr(`The lock file in ${folder} cannot be made: ${reasonOf(error)}\n`);
    return 1;
  }

  // Every save of the result file checks this run's lock (13.7.2), so no step
  // can skip it.
  const resultPath = path.join(folder, RESULT_FILE);
  useSaveCheck(resultPath, () => lock.check());
  try {
    return await runWithLock(folder, options, deps, () => lock.check());
  } catch (error) {
    if (error instanceof Stop) {
      deps.stderr(`${error.message}\n`);
      return error.exitCode;
    }
    throw error;
  } finally {
    useSaveCheck(resultPath, null);
    lock.release();
  }
}

async function runWithLock(
  folder: string,
  options: Options,
  deps: RunDeps,
  checkLock: () => void,
): Promise<number> {
  const keyPath = path.join(folder, KEY_FILE);
  const resultPath = path.join(folder, RESULT_FILE);

  if (!existsSync(keyPath)) {
    const key = makeKey();
    try {
      writeKeyFile(folder, key);
    } catch (error) {
      throw new Stop(`The key file ${keyPath} cannot be saved: ${reasonOf(error)}`);
    }
    deps.stdout(`${firstRunMessage(key.address, keyPath)}\n`);
    return 0;
  }

  const key = readKeyFile(keyPath);
  let result = readResultFile(resultPath);
  const now = deps.now();
  const { set: chosen, created } = chooseSet(result, options, now);
  if (created) {
    writeResultFile(resultPath, result);
  }
  let set = chosen;

  // Every transaction of every step goes through this chain, whose one send
  // function checks the lock (13.7.2, 13.7.3).
  const chain = deps.makeChain(options.rpc, key, checkLock);

  const broken = await inStep(`checking the saved accounts of set ${set.number}`, () =>
    checkSavedAccounts(set, chain),
  );
  if (broken !== null) {
    throw new Stop(brokenSetMessage(broken));
  }

  const missing = listMissing(set, options.wallet);
  const neededLamports = costOf(missing);
  const balanceLamports = await inStep('reading the balance of the setup key', () =>
    chain.getBalance(key.address),
  );

  if (balanceLamports < neededLamports + SPARE_LAMPORTS) {
    throw new Stop(notEnoughSolMessage(key.address, balanceLamports, neededLamports));
  }

  // The token step of 13.7.4 and 13.7.5: mints, metadata, and supply. It also
  // checks every token on every run, so a token whose supply was not made yet
  // is finished. The pools of the Raydium DEXes and the stock come in later
  // tasks of the same feature.
  try {
    set = await makeMissingTokens(set, {
      chain,
      authority: key.address,
      save: (record) => {
        result = withTokenRecord(result, set.number, record);
        writeResultFile(resultPath, result);
      },
    });
  } catch (error) {
    if (error instanceof ChainError) {
      throw await stepStop(`making the tokens of set ${set.number}`, error, {
        chain,
        address: key.address,
        resultPath,
        setNumber: set.number,
        wallet: options.wallet,
        lastBalanceLamports: balanceLamports,
      });
    }
    throw error;
  }

  // The Orca and Meteora pools of 13.7.4 and 13.7.5: the Whirlpool with its
  // tick arrays and position, and the DLMM pair with its position. What exists
  // is skipped; a missing position of an existing pool is made (PD-38).
  try {
    set = await makeMissingPools(set, {
      chain,
      save: (record) => {
        result = withPoolRecord(result, set.number, record);
        writeResultFile(resultPath, result);
      },
    });
  } catch (error) {
    if (error instanceof ChainError) {
      throw await stepStop(`making the pools of set ${set.number}`, error, {
        chain,
        address: key.address,
        resultPath,
        setNumber: set.number,
        wallet: options.wallet,
        lastBalanceLamports: balanceLamports,
      });
    }
    throw error;
  }

  const missingAfter = listMissing(set, options.wallet);
  const neededAfter = costOf(missingAfter);
  const message =
    missingAfter.length === 0
      ? summaryMessage(set, resultPath)
      : progressMessage(set, missingAfter, balanceLamports, neededAfter, key.address, resultPath);
  deps.stdout(`${message}\n`);
  return 0;
}

/**
 * Runs one step of the chain and turns a failed chain call into a stop that
 * names the step (13.7.6).
 */
async function inStep<T>(step: string, action: () => Promise<T>): Promise<T> {
  try {
    return await action();
  } catch (error) {
    if (error instanceof ChainError) {
      throw new Stop(stepFailedMessage(step, error.message));
    }
    throw error;
  }
}

function reasonOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}