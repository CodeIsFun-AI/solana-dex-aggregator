/**
 * The result file `sets.json` (architecture.md 13.7.5).
 *
 * It holds every test set the tool made. A run only adds: nothing in it is
 * removed or replaced. The file is written to a new file and then renamed, so a
 * crash during a write never leaves a broken result file.
 */

import { closeSync, fsyncSync, openSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';

import { isAddress, isSignature } from './base58.js';
import { Stop } from './errors.js';
import {
  ANCHOR_SYMBOL,
  POOL_COSTS_LAMPORTS,
  POOL_PLANS,
  STOCK_COST_LAMPORTS,
  TEST_TOKEN_SYMBOLS,
  TOKEN_COST_LAMPORTS,
  type PoolAccountName,
  type PoolPlan,
  type TestTokenSymbol,
} from './plan.js';
import type { DexName } from './programs.js';
import { DEVNET_DEX_PROGRAMS, METAPLEX_METADATA_PROGRAM, SPL_TOKEN_PROGRAM } from './programs.js';
import type { Chain } from './chain.js';

/** The version of the file layout. */
export const RESULT_FILE_VERSION = 1;

/**
 * The largest set number (13.7.5): `Number.MAX_SAFE_INTEGER`. Up to it the tool
 * counts every whole number exactly; above it one more than a number can give
 * the same number again.
 */
export const MAX_SET_NUMBER = Number.MAX_SAFE_INTEGER;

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
 * The whole file is checked by the rules of 13.7.5 "Reading the file" before it
 * is returned: the form of every record of every set, the known values, the
 * unique keys, and the links between records. The check makes no chain call.
 *
 * @throws {Stop} the file is there but breaks a rule of 13.7.5.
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
    throw notValidResultFile(filePath, new WrongPlace('The file', null, 'is not JSON.'));
  }

  try {
    return checkResultFile(value);
  } catch (error) {
    if (error instanceof WrongPlace) {
      throw notValidResultFile(filePath, error);
    }
    throw error;
  }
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

/** The highest set number in the file, or 0 when the file has no set. */
export function highestSetNumber(result: ResultFile): number {
  return result.sets.reduce((highest, set) => Math.max(highest, set.number), 0);
}

/** The next set number: one above the highest set in the file. */
export function nextSetNumber(result: ResultFile): number {
  return highestSetNumber(result) + 1;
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
 * @throws {Stop} `--set` names a set that does not exist, or `--new-set` has no
 * set number left because the highest set number is the largest.
 */
export function chooseSet(result: ResultFile, options: { set: number | null; newSet: boolean }, now: number): ChosenSet {
  if (options.newSet) {
    const highest = highestSetNumber(result);
    if (highest >= MAX_SET_NUMBER) {
      // This is a wrong option (13.7.1): no set number is left, so the run
      // stops before it adds or saves a set and before any chain call.
      throw new Stop(
        [
          `Option "--new-set": no set number is left, because the highest set number is ${highest}, the largest set number.`,
          'The option "--set <n>" still works on an existing set.',
          'This run made nothing and did not change the result file.',
        ].join('\n'),
      );
    }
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

/** The fields of the file and of each record, exactly as 13.7.5 gives them. */
const FILE_FIELDS = ['version', 'sets'] as const;
const SET_FIELDS = ['number', 'madeAt', 'anchor', 'tokens', 'pools', 'stock'] as const;
const ANCHOR_FIELDS = ['symbol', 'mint'] as const;
const TOKEN_FIELDS = ['symbol', 'mint', 'metadataAccount'] as const;
const POOL_FIELDS = ['number', 'dex', 'symbolA', 'symbolB', 'address', 'accounts'] as const;
const ACCOUNT_FIELDS = ['name', 'address', 'program'] as const;
const STOCK_FIELDS = ['wallet', 'at', 'signature'] as const;

/** A wrong place in the file: the set, the record, the field, and the rule. */
class WrongPlace extends Error {
  readonly where: string;
  readonly field: string | null;
  readonly rule: string;

  constructor(where: string, field: string | null, rule: string) {
    super(`${where}${field === null ? '' : `, field ${field}`}: ${rule}`);
    this.name = 'WrongPlace';
    this.where = where;
    this.field = field;
    this.rule = rule;
  }

  /** The wrong place as one line of the message (13.7.6). */
  describe(): string {
    return this.field === null ? `${this.where} ${this.rule}` : `${this.where}: the field "${this.field}" ${this.rule}`;
  }
}

/** Checks every record of the file with the rules of 13.7.5 and returns it. */
function checkResultFile(value: unknown): ResultFile {
  if (!isRecord(value)) {
    throw new WrongPlace('The file', null, 'must be a JSON object.');
  }
  checkFields(value, 'The file', FILE_FIELDS);

  if (value['version'] !== RESULT_FILE_VERSION) {
    throw new WrongPlace('The file', 'version', `must be ${RESULT_FILE_VERSION}.`);
  }
  const setsValue = value['sets'];
  if (!Array.isArray(setsValue)) {
    throw new WrongPlace('The file', 'sets', 'must be a list of set records.');
  }

  const sets: SetRecord[] = [];
  const numbers = new Set<number>();
  for (let index = 0; index < setsValue.length; index += 1) {
    const set = checkSet(setsValue[index], index);
    if (numbers.has(set.number)) {
      throw new WrongPlace(`set ${set.number}`, 'number', 'must not be the number of another set in the file.');
    }
    numbers.add(set.number);
    sets.push(set);
  }
  return { version: RESULT_FILE_VERSION, sets };
}

function checkSet(value: unknown, index: number): SetRecord {
  const label = setLabelOf(value, index);
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be a record.');
  }
  checkFields(value, label, SET_FIELDS);

  const number = value['number'];
  if (typeof number !== 'number' || !Number.isInteger(number) || number < 1 || number > MAX_SET_NUMBER) {
    throw new WrongPlace(
      label,
      'number',
      `must be a whole number from 1 to ${MAX_SET_NUMBER}, the largest set number.`,
    );
  }

  const madeAt = value['madeAt'];
  if (typeof madeAt !== 'string' || !isToolTime(madeAt)) {
    throw new WrongPlace(
      label,
      'madeAt',
      'must be a UTC time written as the tool writes it, for example 2026-11-25T10:00:00.000Z.',
    );
  }

  const tokenValues = checkList(value['tokens'], label, 'tokens', 'token records');
  const tokens: TokenRecord[] = [];
  const symbols = new Set<string>();
  for (let i = 0; i < tokenValues.length; i += 1) {
    const token = checkToken(tokenValues[i], label, i);
    if (symbols.has(token.symbol)) {
      throw new WrongPlace(
        `${label}, token record ${token.symbol}`,
        'symbol',
        'must not be the symbol of another token record of the same set.',
      );
    }
    symbols.add(token.symbol);
    tokens.push(token);
  }

  const anchor = checkAnchor(value['anchor'], label, tokens);

  const poolValues = checkList(value['pools'], label, 'pools', 'pool records');
  const pools: PoolRecord[] = [];
  const poolNumbers = new Set<number>();
  for (let i = 0; i < poolValues.length; i += 1) {
    const pool = checkPool(poolValues[i], label, i, symbols);
    if (poolNumbers.has(pool.number)) {
      throw new WrongPlace(
        `${label}, pool record ${pool.number}`,
        'number',
        'must not be the number of another pool record of the same set.',
      );
    }
    poolNumbers.add(pool.number);
    pools.push(pool);
  }

  const stockValues = checkList(value['stock'], label, 'stock', 'stock records');
  const stock = stockValues.map((item, i) => checkStock(item, label, i));

  return { number, madeAt, anchor, tokens, pools, stock };
}

/** The name of a set in a message: its number, or its place when it has no valid number. */
function setLabelOf(value: unknown, index: number): string {
  if (isRecord(value)) {
    const number = value['number'];
    if (typeof number === 'number' && Number.isInteger(number) && number >= 1) {
      return `set ${number}`;
    }
  }
  return `set record ${index + 1}`;
}

function checkToken(value: unknown, setLabel: string, index: number): TokenRecord {
  const rawSymbol = isRecord(value) ? value['symbol'] : undefined;
  const label =
    typeof rawSymbol === 'string'
      ? `${setLabel}, token record ${rawSymbol}`
      : `${setLabel}, token record ${index + 1}`;
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be a record.');
  }
  checkFields(value, label, TOKEN_FIELDS);

  const symbol = value['symbol'];
  if (typeof symbol !== 'string' || !isTestTokenSymbol(symbol)) {
    throw new WrongPlace(label, 'symbol', `must be one of ${TEST_TOKEN_SYMBOLS.join(', ')}.`);
  }
  const mint = value['mint'];
  if (typeof mint !== 'string' || !isAddress(mint)) {
    throw new WrongPlace(label, 'mint', 'must be a Solana address: base58 text of 32 bytes.');
  }
  const metadataAccount = value['metadataAccount'];
  if (metadataAccount !== null && (typeof metadataAccount !== 'string' || !isAddress(metadataAccount))) {
    throw new WrongPlace(label, 'metadataAccount', 'must be null or a Solana address: base58 text of 32 bytes.');
  }
  return { symbol, mint, metadataAccount };
}

function checkAnchor(
  value: unknown,
  setLabel: string,
  tokens: readonly TokenRecord[],
): SetRecord['anchor'] {
  if (value === null) {
    return null;
  }
  const label = `${setLabel}, anchor record`;
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be null or a record.');
  }
  checkFields(value, label, ANCHOR_FIELDS);

  const symbol = value['symbol'];
  if (symbol !== ANCHOR_SYMBOL) {
    throw new WrongPlace(label, 'symbol', `must be ${ANCHOR_SYMBOL}, the anchor token of 13.7.4.`);
  }
  const mint = value['mint'];
  if (typeof mint !== 'string' || !isAddress(mint)) {
    throw new WrongPlace(label, 'mint', 'must be a Solana address: base58 text of 32 bytes.');
  }
  const anchorToken = tokens.find((token) => token.symbol === ANCHOR_SYMBOL);
  if (anchorToken === undefined) {
    throw new WrongPlace(
      label,
      'mint',
      `must be the mint of a ${ANCHOR_SYMBOL} token record, but this set has no ${ANCHOR_SYMBOL} token record.`,
    );
  }
  if (mint !== anchorToken.mint) {
    throw new WrongPlace(label, 'mint', `must be the mint of the ${ANCHOR_SYMBOL} token record, ${anchorToken.mint}.`);
  }
  return { symbol: ANCHOR_SYMBOL, mint };
}

function checkPool(
  value: unknown,
  setLabel: string,
  index: number,
  tokenSymbols: ReadonlySet<string>,
): PoolRecord {
  const rawNumber = isRecord(value) ? value['number'] : undefined;
  const label =
    typeof rawNumber === 'number' ? `${setLabel}, pool record ${rawNumber}` : `${setLabel}, pool record ${index + 1}`;
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be a record.');
  }
  checkFields(value, label, POOL_FIELDS);

  const number = value['number'];
  if (typeof number !== 'number' || !Number.isInteger(number) || number < 1 || number > 5) {
    throw new WrongPlace(label, 'number', 'must be a whole pool number, 1 to 5.');
  }
  const plan = POOL_PLANS.find((candidate) => candidate.number === number);
  if (plan === undefined) {
    throw new WrongPlace(label, 'number', 'must be a whole pool number, 1 to 5.');
  }

  const dex = value['dex'];
  if (dex !== plan.dex) {
    throw new WrongPlace(label, 'dex', `must be "${plan.dex}" for pool ${number}.`);
  }

  const symbolA = value['symbolA'];
  const symbolB = value['symbolB'];
  const [first, second] = plan.symbols;
  if (typeof symbolA !== 'string' || !plan.symbols.includes(symbolA as TestTokenSymbol)) {
    throw new WrongPlace(label, 'symbolA', `must be ${first} or ${second}, the two tokens of pool ${number}.`);
  }
  if (typeof symbolB !== 'string' || !plan.symbols.includes(symbolB as TestTokenSymbol)) {
    throw new WrongPlace(label, 'symbolB', `must be ${first} or ${second}, the two tokens of pool ${number}.`);
  }
  if (symbolA === symbolB) {
    throw new WrongPlace(label, 'symbolB', `must be the other token of pool ${number}, not ${symbolB}.`);
  }
  if (!tokenSymbols.has(symbolA)) {
    throw new WrongPlace(label, 'symbolA', `must have a ${symbolA} token record in this set, but there is none.`);
  }
  if (!tokenSymbols.has(symbolB)) {
    throw new WrongPlace(label, 'symbolB', `must have a ${symbolB} token record in this set, but there is none.`);
  }

  const address = value['address'];
  if (typeof address !== 'string' || !isAddress(address)) {
    throw new WrongPlace(label, 'address', 'must be a Solana address: base58 text of 32 bytes.');
  }

  const accountValues = checkList(value['accounts'], label, 'accounts', 'pool account records');
  const accounts: PoolAccountRecord[] = [];
  const names = new Set<string>();
  for (let i = 0; i < accountValues.length; i += 1) {
    const account = checkPoolAccount(accountValues[i], label, plan, i);
    if (names.has(account.name)) {
      throw new WrongPlace(
        `${label}, account record ${account.name}`,
        'name',
        'must not be the name of another account of the same pool.',
      );
    }
    names.add(account.name);
    accounts.push(account);
  }

  return {
    number,
    dex: plan.dex,
    symbolA: symbolA as TestTokenSymbol,
    symbolB: symbolB as TestTokenSymbol,
    address,
    accounts,
  };
}

function checkPoolAccount(value: unknown, poolLabel: string, plan: PoolPlan, index: number): PoolAccountRecord {
  const rawName = isRecord(value) ? value['name'] : undefined;
  const label =
    typeof rawName === 'string'
      ? `${poolLabel}, account record ${rawName}`
      : `${poolLabel}, account record ${index + 1}`;
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be a record.');
  }
  checkFields(value, label, ACCOUNT_FIELDS);

  const name = value['name'];
  if (typeof name !== 'string' || !plan.accounts.includes(name as PoolAccountName)) {
    const allowed = plan.accounts.length === 0 ? 'that pool has no extra account' : plan.accounts.join(', ');
    throw new WrongPlace(label, 'name', `must be a name in the tool's list for pool ${plan.number} (${allowed}).`);
  }
  const address = value['address'];
  if (typeof address !== 'string' || !isAddress(address)) {
    throw new WrongPlace(label, 'address', 'must be a Solana address: base58 text of 32 bytes.');
  }
  const program = value['program'];
  if (typeof program !== 'string' || !isAddress(program)) {
    throw new WrongPlace(label, 'program', 'must be a Solana address: base58 text of 32 bytes.');
  }
  return { name: name as PoolAccountName, address, program };
}

function checkStock(value: unknown, setLabel: string, index: number): StockRecord {
  const label = `${setLabel}, stock record ${index + 1}`;
  if (!isRecord(value)) {
    throw new WrongPlace(label, null, 'must be a record.');
  }
  checkFields(value, label, STOCK_FIELDS);

  const wallet = value['wallet'];
  if (typeof wallet !== 'string' || !isAddress(wallet)) {
    throw new WrongPlace(label, 'wallet', 'must be a Solana address: base58 text of 32 bytes.');
  }
  const at = value['at'];
  if (typeof at !== 'string' || !isToolTime(at)) {
    throw new WrongPlace(
      label,
      'at',
      'must be a UTC time written as the tool writes it, for example 2026-11-25T10:00:00.000Z.',
    );
  }
  const signature = value['signature'];
  if (typeof signature !== 'string' || !isSignature(signature)) {
    throw new WrongPlace(label, 'signature', 'must be a transaction signature: base58 text of 64 bytes.');
  }
  return { wallet, at, signature };
}

function checkList(value: unknown, setLabel: string, field: string, what: string): unknown[] {
  if (!Array.isArray(value)) {
    throw new WrongPlace(setLabel, field, `must be a list of ${what}.`);
  }
  return value;
}

/** Every field of the table must be there, and no other field may be there (13.7.5). */
function checkFields(record: Record<string, unknown>, where: string, allowed: readonly string[]): void {
  for (const field of allowed) {
    if (!Object.prototype.hasOwnProperty.call(record, field)) {
      throw new WrongPlace(where, field, 'is missing.');
    }
  }
  for (const field of Object.keys(record)) {
    if (!allowed.includes(field)) {
      throw new WrongPlace(where, field, 'is not a known field.');
    }
  }
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isTestTokenSymbol(text: string): text is TestTokenSymbol {
  return (TEST_TOKEN_SYMBOLS as readonly string[]).includes(text);
}

/** True when the text is a time that reads and writes back the same, as the tool writes it. */
function isToolTime(text: string): boolean {
  const time = Date.parse(text);
  return !Number.isNaN(time) && new Date(time).toISOString() === text;
}

/** The "Result file not valid" stop of 13.7.6. */
function notValidResultFile(filePath: string, wrong: WrongPlace): Stop {
  return new Stop(
    [
      `Result file not valid: ${filePath}`,
      wrong.describe(),
      '',
      'The run made nothing and did not change the file.',
      'Fix that place in the file, or put back a good copy of it.',
      'A run with no result file makes a new set 1, with new addresses.',
    ].join('\n'),
  );
}

function isNotFound(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'ENOENT';
}