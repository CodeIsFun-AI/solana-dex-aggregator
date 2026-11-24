/**
 * Test help: a temporary key folder, a fake chain, and a run of the tool.
 */

import { mkdtempSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import type { Chain } from '../src/chain.js';
import { ChainError } from '../src/errors.js';
import {
  DEVNET_DEX_PROGRAMS,
  DEVNET_OPENBOOK_PROGRAM,
  METAPLEX_METADATA_PROGRAM,
} from '../src/programs.js';
import { runSetup } from '../src/run.js';
import type { PoolRecord, ResultFile, SetRecord, TokenRecord } from '../src/result-file.js';

/** A fixed start time, so tests do not depend on the wall clock. */
export const FIXED_NOW = Date.parse('2026-11-25T10:00:00.000Z');

/** 32-byte addresses in the base58 text form, for fixtures. */
export const ADDRESS = {
  token1: 'So11111111111111111111111111111111111111112',
  token2: 'EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v',
  token3: 'Es9vMFrzaCERmJfrF4H2FYD4KCoNkY11McCe8BenwNYB',
  token4: 'DezXAZ8z7PnrnRJjz3wXBoRgixCa6xjnB7YaB1pPB263',
  token5: 'JUPyiwrYJFskUPiHa7hkeR8VUtAeFoSYbKedZNsDvCN',
  token6: 'mSoLzYCxHdYgdzU16g5QSh3i5K3z3KZK7ytfqcJm7So',
  metadata1: '9xQeWvG816bUx9EPjHmaT23yvVM2ZWbrrpZb9PusVFin',
  metadata2: 'AEauWRrpn9Cs6GXujzdp1YhMmv2288kBtHGsEtaXLSwa',
  metadata3: 'H9EqZPsEQWwqUjqXKZYSKUvJmJEXbVAgbmXMTsZTgYAh',
  metadata4: 'Czfq3xZZDmsdGdUyrNLtRhGc47cXMa29HHwDLcUCxcmz',
  metadata5: '4k3Dyjzvzp8eMZWUXbBCjEvwSkkk59S5iCNLY3QrkX6R',
  metadata6: '7xKXtg2CW87d97TXJSDpbD5jBkheTqA83TZRuJosgAsU',
  pool1: '5quBtoiQqxF9Jv6KYKctB59NT3gtJD2Y65kdnB1Uev3h',
  pool2: '58oQChx4yWmvKdwLLZzBi4ChoCc2fqCUWBkwMihLYQo2',
  pool3: '6UeJYTLU1adaoHWeApWsoj1xNEDbWA2RhM2DLc8CrDDi',
  pool4: '3ucNos4NdWX6qGHXWqh7tqAjA1gJ6dSMhZM1TWQp4SE9',
  pool5: '5YXQp8EjbAmXqPHTsFY9BcYH4RPSRRNjAxCGqRNw2bsr',
  market1: 'EoTcMgcDRTJVZDMZWBoU6rhYHZfkNTVEAfz3uUJRcYGj',
  position1: 'CAMMCzo5YL8w4VFF8KVHrK22GGUsp5VTaW7grrKgrWqK',
  position2: 'whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc',
  position3: 'LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo',
} as const;

/** A temporary key folder, removed after the test. */
export function tempFolder(): string {
  return mkdtempSync(path.join(os.tmpdir(), 'dexagg-devnet-setup-'));
}

/** Removes a temporary folder. */
export function removeFolder(folder: string): void {
  rmSync(folder, { recursive: true, force: true });
}

/** The environment of a run on the folder. */
export function folderEnv(folder: string): Record<string, string | undefined> {
  return { DEXAGG_DEVNET_HOME: folder };
}

/** What the chain returned, for the fake chain. */
export class FakeChain implements Chain {
  readonly balances = new Map<string, bigint>();
  /** address → owner program. An address that is not here is gone. */
  readonly owners = new Map<string, string>();
  /** Every chain call, in order. */
  readonly calls: string[] = [];
  /** When set, `getBalance` fails with it. */
  failBalanceWith: ChainError | null = null;

  async getBalance(address: string): Promise<bigint> {
    this.calls.push(`getBalance ${address}`);
    if (this.failBalanceWith !== null) {
      throw this.failBalanceWith;
    }
    return this.balances.get(address) ?? 0n;
  }

  async getAccountOwner(address: string): Promise<string | null> {
    this.calls.push(`getAccountInfo ${address}`);
    return this.owners.get(address) ?? null;
  }
}

/** The output and exit code of a run. */
export interface RunOutput {
  readonly code: number;
  readonly out: string;
  readonly err: string;
  /** Everything the run printed, stdout and stderr. */
  readonly all: string;
}

/** Runs the tool on the folder, with the fake chain. */
export async function runTool(
  env: Record<string, string | undefined>,
  argv: readonly string[],
  chain: Chain,
  now: number = FIXED_NOW,
): Promise<RunOutput> {
  const out: string[] = [];
  const err: string[] = [];
  const code = await runSetup(argv, {
    env,
    stdout: (text) => {
      out.push(text);
    },
    stderr: (text) => {
      err.push(text);
    },
    now: () => now,
    makeChain: () => chain,
  });
  const outText = out.join('');
  const errText = err.join('');
  return { code, out: outText, err: errText, all: outText + errText };
}

const TOKEN_SYMBOLS: TokenRecord['symbol'][] = ['TST1', 'TST2', 'TST3', 'TST4', 'TST5', 'TST6'];
const TOKEN_MINTS = [ADDRESS.token1, ADDRESS.token2, ADDRESS.token3, ADDRESS.token4, ADDRESS.token5, ADDRESS.token6];
const METADATA_ACCOUNTS = [
  ADDRESS.metadata1,
  ADDRESS.metadata2,
  ADDRESS.metadata3,
  ADDRESS.metadata4,
  ADDRESS.metadata5,
  ADDRESS.metadata6,
];

/** A token record of a fixture set. */
export function tokenRecord(index: number): TokenRecord {
  return {
    symbol: TOKEN_SYMBOLS[index] as TokenRecord['symbol'],
    mint: TOKEN_MINTS[index] as string,
    metadataAccount: METADATA_ACCOUNTS[index] as string,
  };
}

/** The pool plans of a fixture set: the DEX, its two symbols, and its extra accounts. */
const POOL_FIXTURES: { number: number; dex: PoolRecord['dex']; a: TokenRecord['symbol']; b: TokenRecord['symbol'] }[] = [
  { number: 1, dex: 'Raydium AMM v4', a: 'TST1', b: 'TST2' },
  { number: 2, dex: 'Raydium CPMM', a: 'TST2', b: 'TST3' },
  { number: 3, dex: 'Orca Whirlpools', a: 'TST3', b: 'TST4' },
  { number: 4, dex: 'Raydium CLMM', a: 'TST4', b: 'TST5' },
  { number: 5, dex: 'Meteora DLMM', a: 'TST5', b: 'TST6' },
];

/** A pool record of a fixture set, with the extra accounts that pool needs. */
export function poolRecord(number: number): PoolRecord {
  const fixture = POOL_FIXTURES.find((candidate) => candidate.number === number);
  if (fixture === undefined) {
    throw new Error(`No fixture for pool ${number}.`);
  }
  const address = [ADDRESS.pool1, ADDRESS.pool2, ADDRESS.pool3, ADDRESS.pool4, ADDRESS.pool5][number - 1] as string;
  const accounts: PoolRecord['accounts'][number][] = [];
  if (number === 1) {
    accounts.push({ name: 'market', address: ADDRESS.market1, program: DEVNET_OPENBOOK_PROGRAM });
  }
  if (number >= 3) {
    const position = [ADDRESS.position1, ADDRESS.position2, ADDRESS.position3][number - 3] as string;
    accounts.push({ name: 'position', address: position, program: DEVNET_DEX_PROGRAMS[fixture.dex] });
  }
  return {
    number,
    dex: fixture.dex,
    symbolA: fixture.a,
    symbolB: fixture.b,
    address,
    accounts,
  };
}

/** A complete set of a fixture: every token and pool, with every saved account. */
export function completeSet(number: number, now: number = FIXED_NOW): SetRecord {
  return {
    number,
    madeAt: new Date(now).toISOString(),
    anchor: { symbol: 'TST3', mint: ADDRESS.token3 },
    tokens: TOKEN_SYMBOLS.map((_symbol, index) => tokenRecord(index)),
    pools: POOL_FIXTURES.map((fixture) => poolRecord(fixture.number)),
    stock: [],
  };
}

/** Puts every saved account of the set on the fake chain, with its owner. */
export function putSetOnChain(chain: FakeChain, set: SetRecord): void {
  for (const token of set.tokens) {
    chain.owners.set(token.mint, 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
    if (token.metadataAccount !== null) {
      chain.owners.set(token.metadataAccount, METAPLEX_METADATA_PROGRAM);
    }
  }
  for (const pool of set.pools) {
    chain.owners.set(pool.address, DEVNET_DEX_PROGRAMS[pool.dex]);
    for (const account of pool.accounts) {
      chain.owners.set(account.address, account.program);
    }
  }
}

/** A result file that holds the given sets. */
export function resultFileOf(sets: SetRecord[]): ResultFile {
  return { version: 1, sets };
}