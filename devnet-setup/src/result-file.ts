/**
 * The result file `sets.json` (architecture.md 13.7.5).
 *
 * It holds every test set the tool made. A run only adds: nothing in it is
 * removed or replaced. The file is written to a new file and then renamed, so a
 * crash during a write never leaves a broken result file.
 */

import { closeSync, fsyncSync, openSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';

import { isAddress } from './base58.js';
import { Stop } from './errors.js';
import {
  ANCHOR_SYMBOL,
  POOL_COSTS_LAMPORTS,
  POOL_PLANS,
  STOCK_COST_LAMPORTS,
  TEST_TOKEN_SYMBOLS,
  TOKEN_COST_LAMPORTS,
  type PoolAccountName,
  type TestTokenSymbol,
} from './plan.js';
import type { DexName } from './programs.js';
import { DEVNET_DEX_PROGRAMS, METAPLEX_METADATA_PROGRAM, SPL_TOKEN_PROGRAM } from './programs.js';
import type { Chain } from './chain.js';

/** The version of the file layout. */
export const RESULT_FILE_VERSION = 1;

/** One test token of a set (13.7.5). */
export interface TokenRecord {
  readonly symbol: TestTokenSymbol;
  readonly mint: string;
  readonly metadataAccount: string | null;
}

/** One account made beside a pool account, with the program that owns it. */
export interface PoolAccountRecord {
  readonly name: PoolAccountName;
  readonly address: string;
  readonly program: string;
}

/** One test pool of a set (13.7.5). */
export interface PoolRecord {
  readonly number: number;
  readonly dex: DexName;
  readonly symbolA: TestTokenSymbol;
  readonly symbolB: TestTokenSymbol;
  readonly address: string;
  /** The other accounts made for the pool, such as its market or its position. */
  readonly accounts: readonly PoolAccountRecord[];
}

/** One stock transfer to a wallet (13.7.5). */
export interface StockRecord {
  readonly wallet: string;
  readonly at: string;
  readonly signature: string;
}

/** One test set (13.7.5). */
export interface SetRecord {
  readonly number: number;
  readonly madeAt: string;
  readonly anchor: { readonly symbol: TestTokenSymbol; readonly mint: string } | null;
  readonly tokens: readonly TokenRecord[];
  readonly pools: readonly PoolRecord[];
  readonly stock: readonly StockRecord[];
}

/** The whole result file. */
export interface ResultFile {
  readonly version: number;
  readonly sets: SetRecord[];
}

/** The file writing steps, so a test can make one of them fail. */
export interface ResultFileWriter {
  writeFile(filePath: string, text: string): void;
  rename(from: string, to: string): void;
  remove(filePath: string): void;
}

/** Writes a new file with mode 600 and flushes it to the disk. */
const nodeWriter: ResultFileWriter = {
  writeFile(filePath, text) {
    const fd = openSync(filePath, 'w', 0o600);
    try {
      writeFileSync(fd, text);
      fsyncSync(fd);
    } finally {
      closeSync(fd);
    }
  },
  rename(from, to) {
    renameSync(from, to);
  },
  remove(filePath) {
    rmSync(filePath, { force: true });
  },
};

/** An empty result file: the tool made nothing yet. */
export function emptyResultFile(): ResultFile {
  return { version: RESULT_FILE_VERSION, sets: [] };
}

/**
 * Reads the result file. A file that is not there is an empty result file.
 *
 * @throws {Stop} the file is there but is not a result file of this tool.
 */
export function readResultFile(filePath: string): ResultFile {
  let text: string;
  try {
    text = readFileSync(filePath, 'utf8');
  } catch (error) {
    if (isNotFound(error)) {
      return emptyResultFile();
    }
    throw new Stop(`The result file ${filePath} cannot be read. Check the folder and try again.`);
  }

  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch {
    throw brokenResultFile(filePath);
  }
  if (!isResultFile(value)) {
    throw brokenResultFile(filePath);
  }
  return value;
}

/**
 * The lock check of the run that works on each result file, by file path
 * (13.7.2). The run sets it once, after it took the lock.
 */
const saveChecks = new Map<string, () => void>();

/**
 * Binds the lock check of the run to its result file, so every save of that
 * file checks the lock first (13.7.2).
 *
 * The run calls this once, after it took the lock, and passes null when it
 * ends. The check is kept here, so a step that saves a record cannot skip it.
 */
export function useSaveCheck(filePath: string, check: (() => void) | null): void {
  if (check === null) {
    saveChecks.delete(filePath);
  } else {
    saveChecks.set(filePath, check);
  }
}

/**
 * Writes the result file: a new file, then a rename over the old one.
 *
 * The one save function checks the run's lock before every save (13.7.2), so no
 * step can skip it.
 *
 * @throws {Stop} the lock is lost, or the file could not be written.
 */
export function writeResultFile(filePath: string, result: ResultFile, writer: ResultFileWriter = nodeWriter): void {
  saveChecks.get(filePath)?.();
  const tempPath = `${filePath}.tmp`;
  const text = `${JSON.stringify(result, null, 2)}\n`;
  try {
    writer.writeFile(tempPath, text);
    writer.rename(tempPath, filePath);
  } catch (error) {
    try {
      writer.remove(tempPath);
    } catch {
      // The old result file is still in place; a leftover new file is harmless.
    }
    throw new Stop(
      `The result file ${filePath} could not be saved: ${error instanceof Error ? error.message : String(error)}\n` +
        'What the tool made before this point is kept in the last saved result file.',
    );
  }
}

/** The next set number: one above the highest set in the file. */
export function nextSetNumber(result: ResultFile): number {
  return result.sets.reduce((highest, set) => Math.max(highest, set.number), 0) + 1;
}

/**
 * A copy of the result file with one token record added or replaced (13.7.5).
 * A run saves the record after each part that made something.
 */
export function withTokenRecord(result: ResultFile, setNumber: number, record: TokenRecord): ResultFile {
  return {
    version: result.version,
    sets: result.sets.map((set) => {
      if (set.number !== setNumber) {
        return set;
      }
      const exists = set.tokens.some((token) => token.symbol === record.symbol);
      return {
        ...set,
        tokens: exists
          ? set.tokens.map((token) => (token.symbol === record.symbol ? record : token))
          : [...set.tokens, record],
      };
    }),
  };
}

/** A new, empty set. */
export function newSet(number: number, now: number): SetRecord {
  return {
    number,
    madeAt: new Date(now).toISOString(),
    anchor: null,
    tokens: [],
    pools: [],
    stock: [],
  };
}

/** The set a run works on, and whether the run made it. */
export interface ChosenSet {
  readonly set: SetRecord;
  readonly created: boolean;
}

/**
 * Chooses the set of a run (13.7.1, 13.7.5).
 *
 * @throws {Stop} `--set` names a set that does not exist.
 */
export function chooseSet(result: ResultFile, options: { set: number | null; newSet: boolean }, now: number): ChosenSet {
  if (options.newSet) {
    const set = newSet(nextSetNumber(result), now);
    result.sets.push(set);
    return { set, created: true };
  }

  if (options.set !== null) {
    const found = result.sets.find((set) => set.number === options.set);
    if (found === undefined) {
      const known = result.sets.length === 0 ? 'there is no set yet' : `the sets are ${setNumbers(result)}`;
      throw new Stop(`Option "--set ${options.set}": set ${options.set} does not exist (${known}).`);
    }
    return { set: found, created: false };
  }

  const first = result.sets.find((set) => set.number === 1);
  if (first !== undefined) {
    return { set: first, created: false };
  }
  const set = newSet(1, now);
  result.sets.push(set);
  return { set, created: true };
}

function setNumbers(result: ResultFile): string {
  return result.sets.map((set) => String(set.number)).join(', ');
}

/** One part of a set that the run must make, with its cost (13.7.6). */
export interface MissingPart {
  readonly kind: 'token' | 'pool' | 'stock';
  readonly label: string;
  readonly costLamports: bigint;
}

/**
 * The parts of a set that are not made yet, in the order the run makes them:
 * tokens, pools, then the stock (13.7.5).
 */
export function listMissing(set: SetRecord, wallet: string | null): MissingPart[] {
  const missing: MissingPart[] = [];

  for (const symbol of TEST_TOKEN_SYMBOLS) {
    if (!hasToken(set, symbol)) {
      missing.push({
        kind: 'token',
        label: `${symbol} token with its metadata and supply`,
        costLamports: TOKEN_COST_LAMPORTS,
      });
    }
  }

  for (const plan of POOL_PLANS) {
    if (!hasPool(set, plan.number)) {
      const cost = POOL_COSTS_LAMPORTS.get(plan.number);
      if (cost === undefined) {
        throw new Error(`Pool ${plan.number} has no cost in the plan.`);
      }
      missing.push({
        kind: 'pool',
        label: `Pool ${plan.number} ${plan.dex} (${plan.symbols[0]}-${plan.symbols[1]})`,
        costLamports: cost,
      });
    }
  }

  // Every run with `--wallet` sends the stock again (13.7.4).
  if (wallet !== null) {
    missing.push({ kind: 'stock', label: `Stock of the test tokens for ${wallet}`, costLamports: STOCK_COST_LAMPORTS });
  }

  return missing;
}

/** The cost of what is missing, in lamports. */
export function costOf(parts: readonly MissingPart[]): bigint {
  return parts.reduce((sum, part) => sum + part.costLamports, 0n);
}

/** True when the set holds a complete token record for the symbol. */
function hasToken(set: SetRecord, symbol: TestTokenSymbol): boolean {
  return set.tokens.some(
    (token) => token.symbol === symbol && isAddress(token.mint) && token.metadataAccount !== null && isAddress(token.metadataAccount),
  );
}

/** True when the set holds a complete pool record for the pool number (13.7.5). */
function hasPool(set: SetRecord, number: number): boolean {
  const plan = POOL_PLANS.find((candidate) => candidate.number === number);
  if (plan === undefined) {
    return false;
  }
  const record = set.pools.find((pool) => pool.number === number);
  if (record === undefined || !isAddress(record.address)) {
    return false;
  }
  return plan.accounts.every((name) => record.accounts.some((account) => account.name === name && isAddress(account.address)));
}

/** One saved account of a set, with the program that must own it. */
export interface SavedAccount {
  readonly name: string;
  readonly address: string;
  readonly program: string;
}

/**
 * Every saved account of a set, with the program that owns it (13.7.5).
 *
 * @throws {Stop} the set holds an address that is not a Solana address.
 */
export function savedAccounts(set: SetRecord): SavedAccount[] {
  const saved: SavedAccount[] = [];
  for (const token of set.tokens) {
    saved.push({ name: `mint of ${token.symbol}`, address: token.mint, program: SPL_TOKEN_PROGRAM });
    if (token.metadataAccount !== null) {
      saved.push({
        name: `metadata account of ${token.symbol}`,
        address: token.metadataAccount,
        program: METAPLEX_METADATA_PROGRAM,
      });
    }
  }
  for (const pool of set.pools) {
    saved.push({ name: `pool ${pool.number} account`, address: pool.address, program: DEVNET_DEX_PROGRAMS[pool.dex] });
    for (const account of pool.accounts) {
      saved.push({ name: `${account.name} of pool ${pool.number}`, address: account.address, program: account.program });
    }
  }

  for (const account of saved) {
    if (!isAddress(account.address)) {
      throw new Stop(
        `Set ${set.number} is broken: the ${account.name} has "${account.address}", which is not a Solana address.\n` +
          'Make a new set with --new-set.',
      );
    }
  }
  return saved;
}

/** What is wrong with a saved account of a set. */
export interface BrokenAccount {
  readonly setNumber: number;
  readonly account: SavedAccount;
  /** The owner the chain gave, or null when the account is gone. */
  readonly actualOwner: string | null;
}

/**
 * Checks every saved account of the set on the chain: it is there, and the
 * expected program owns it (13.7.5).
 */
export async function checkSavedAccounts(set: SetRecord, chain: Chain): Promise<BrokenAccount | null> {
  for (const account of savedAccounts(set)) {
    const actualOwner = await chain.getAccountOwner(account.address);
    if (actualOwner !== account.program) {
      return { setNumber: set.number, account, actualOwner };
    }
  }
  return null;
}

/** The anchor symbol of a set, for the summary (13.7.4). */
export function anchorSymbol(set: SetRecord): TestTokenSymbol {
  return set.anchor?.symbol ?? ANCHOR_SYMBOL;
}

function isResultFile(value: unknown): value is ResultFile {
  if (typeof value !== 'object' || value === null) {
    return false;
  }
  const candidate = value as { version?: unknown; sets?: unknown };
  if (candidate.version !== RESULT_FILE_VERSION || !Array.isArray(candidate.sets)) {
    return false;
  }
  return candidate.sets.every(isSetRecord);
}

function isSetRecord(value: unknown): value is SetRecord {
  if (typeof value !== 'object' || value === null) {
    return false;
  }
  const set = value as Record<string, unknown>;
  return (
    typeof set['number'] === 'number' &&
    Number.isInteger(set['number']) &&
    set['number'] >= 1 &&
    typeof set['madeAt'] === 'string' &&
    Array.isArray(set['tokens']) &&
    Array.isArray(set['pools']) &&
    Array.isArray(set['stock'])
  );
}

function brokenResultFile(filePath: string): Stop {
  return new Stop(
    `The result file ${filePath} is not a result file of this tool.\n` +
      'Move it away and run the tool again. A set is only made from a valid file.',
  );
}

function isNotFound(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'ENOENT';
}