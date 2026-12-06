/**
 * Test help: a temporary key folder, a fake chain, and a run of the tool.
 */

import { mkdtempSync, rmSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import { TOKEN_PROGRAM_ID, getAssociatedTokenAddressSync } from '@solana/spl-token';
import { Keypair, PublicKey } from '@solana/web3.js';

import {
  isInsufficientSolError,
  type Chain,
  type MadePool,
  type MadePoolAccount,
  type MintInfo,
  type PoolToken,
  type RaydiumPoolNumber,
} from '../src/chain.js';
import { ChainError } from '../src/errors.js';
import { TEST_TOKEN_DECIMALS, TEST_TOKEN_SUPPLY } from '../src/plan.js';
import {
  DEVNET_DEX_PROGRAMS,
  DEVNET_OPENBOOK_PROGRAM,
  METAPLEX_METADATA_PROGRAM,
  SPL_TOKEN_PROGRAM,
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
  /** mint address → its decimals and supply. */
  readonly mints = new Map<string, { decimals: number; supply: bigint }>();
  /** metadata account address → the mint it belongs to and its symbol. */
  readonly metadata = new Map<string, { mint: string; symbol: string }>();
  /** token account address → its amount. */
  readonly tokenAccounts = new Map<string, bigint>();
  /** Every chain call, in order. */
  readonly calls: string[] = [];
  /** When set, `getBalance` fails with it. */
  failBalanceWith: ChainError | null = null;
  /** When set, the n-th call of `getBalance` (counting from 1) fails with its error. */
  failBalanceAt: { at: number; error: ChainError } | null = null;
  /** When set, the n-th call of `method` (counting from 1) fails with `error`. */
  failCall: { method: string; at: number; error: ChainError } | null = null;
  /**
   * The run's lock check. Every transaction calls it right before it is sent,
   * as the real chain does in its one send function (13.7.2, 13.7.3).
   */
  lockCheck: () => void = () => {};
  /**
   * Called after the lock check of a transaction, before the transaction is
   * sent, so a test can take the lock over in the middle of a transaction.
   */
  afterLockCheck: ((method: string) => void) | null = null;
  private readonly counters = new Map<string, number>();
  private balanceCalls = 0;

  async getBalance(address: string): Promise<bigint> {
    this.calls.push(`getBalance ${address}`);
    this.balanceCalls += 1;
    if (this.failBalanceAt !== null && this.failBalanceAt.at === this.balanceCalls) {
      throw this.failBalanceAt.error;
    }
    if (this.failBalanceWith !== null) {
      throw this.failBalanceWith;
    }
    return this.balances.get(address) ?? 0n;
  }

  async getAccountOwner(address: string): Promise<string | null> {
    this.calls.push(`getAccountInfo ${address}`);
    return this.owners.get(address) ?? null;
  }

  async getMint(address: string): Promise<MintInfo | null> {
    this.calls.push(`getMint ${address}`);
    const mint = this.mints.get(address);
    return mint === undefined ? null : { decimals: mint.decimals, supply: mint.supply };
  }

  async getTokenAccountAmount(mint: string, owner: string): Promise<bigint | null> {
    const address = tokenAccountAddress(mint, owner);
    this.calls.push(`getTokenAccountAmount ${address}`);
    return this.tokenAccounts.get(address) ?? null;
  }

  async getMetadataAccount(mint: string): Promise<{ address: string; symbol: string } | null> {
    this.calls.push(`getMetadataAccount ${mint}`);
    const address = metadataAddress(mint);
    const metadata = this.metadata.get(address);
    return metadata === undefined ? null : { address, symbol: metadata.symbol };
  }

  async createMint(decimals: number, _authority: string): Promise<string> {
    await this.hit('createMint');
    const address = Keypair.generate().publicKey.toBase58();
    this.mints.set(address, { decimals, supply: 0n });
    this.owners.set(address, SPL_TOKEN_PROGRAM);
    this.calls.push(`createMint ${address}`);
    return address;
  }

  async createMetadata(mint: string, _name: string, symbol: string, _uri: string): Promise<string> {
    await this.hit('createMetadata');
    const address = metadataAddress(mint);
    this.metadata.set(address, { mint, symbol });
    this.owners.set(address, METAPLEX_METADATA_PROGRAM);
    this.calls.push(`createMetadata ${address} ${symbol}`);
    return address;
  }

  async mintSupply(mint: string, owner: string, amount: bigint): Promise<void> {
    await this.hit('mintSupply');
    const address = tokenAccountAddress(mint, owner);
    this.owners.set(address, SPL_TOKEN_PROGRAM);
    this.tokenAccounts.set(address, (this.tokenAccounts.get(address) ?? 0n) + amount);
    const current = this.mints.get(mint);
    if (current !== undefined) {
      current.supply += amount;
    }
    this.calls.push(`mintSupply ${mint} ${amount.toString()}`);
  }

  async createRaydiumPool(
    poolNumber: RaydiumPoolNumber,
    tokens: readonly [PoolToken, PoolToken],
  ): Promise<MadePool> {
    await this.hit('createRaydiumPool');
    const dex = POOL_DEX[poolNumber];
    const address = Keypair.generate().publicKey.toBase58();
    this.owners.set(address, DEVNET_DEX_PROGRAMS[dex]);
    const accounts: MadePoolAccount[] = [];
    if (poolNumber === 1) {
      // The AMM v4 pool has its own OpenBook market (13.7.4).
      const market = Keypair.generate().publicKey.toBase58();
      this.owners.set(market, DEVNET_OPENBOOK_PROGRAM);
      accounts.push({ name: 'market', address: market, program: DEVNET_OPENBOOK_PROGRAM });
    }
    this.calls.push(
      `createRaydiumPool ${poolNumber} ${tokens[0].address} ${tokens[1].address} ${address}`,
    );
    return { address, accounts };
  }

  async openClmmPosition(poolAddress: string): Promise<MadePoolAccount> {
    await this.hit('openClmmPosition');
    const address = Keypair.generate().publicKey.toBase58();
    const program = DEVNET_DEX_PROGRAMS['Raydium CLMM'];
    this.owners.set(address, program);
    this.calls.push(`openClmmPosition ${poolAddress} ${address}`);
    return { name: 'position', address, program };
  }

  /** The n-th call of a method, so a test can make one of them fail. */
  private async hit(method: string): Promise<void> {
    // Every transaction checks the run's lock right before it is sent, as the
    // real chain does in `sendAndConfirm` (13.7.2, 13.7.3).
    this.lockCheck();
    this.afterLockCheck?.(method);
    const count = (this.counters.get(method) ?? 0) + 1;
    this.counters.set(method, count);
    if (this.failCall?.method === method && this.failCall.at === count) {
      throw this.failCall.error;
    }
  }
}

/** The associated token account address of `owner` for `mint`. */
export function tokenAccountAddress(mint: string, owner: string): string {
  return getAssociatedTokenAddressSync(new PublicKey(mint), new PublicKey(owner), false, TOKEN_PROGRAM_ID).toBase58();
}

/** The Metaplex metadata account address of a mint (6.2). */
export function metadataAddress(mint: string): string {
  const program = new PublicKey(METAPLEX_METADATA_PROGRAM);
  const [address] = PublicKey.findProgramAddressSync(
    [Buffer.from('metadata'), program.toBuffer(), new PublicKey(mint).toBuffer()],
    program,
  );
  return address.toBase58();
}

/** The output and exit code of a run. */
export interface RunOutput {
  readonly code: number;
  readonly out: string;
  readonly err: string;
  /** Everything the run printed, stdout and stderr. */
  readonly all: string;
}

/**
 * Runs the tool on the folder, with the fake chain.
 *
 * `now` is a fixed time, or a function so a test can move the clock with fake
 * timers (13.7.2: the renewal and the 5-minute limits).
 */
export async function runTool(
  env: Record<string, string | undefined>,
  argv: readonly string[],
  chain: FakeChain,
  now: number | (() => number) = FIXED_NOW,
): Promise<RunOutput> {
  const clock = typeof now === 'function' ? now : () => now;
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
    now: clock,
    makeChain: (_rpcUrl, _key, lockCheck) => {
      chain.lockCheck = lockCheck;
      return chain;
    },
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

/** The DEX of each Raydium pool this tool makes (13.7.4). */
const POOL_DEX: Record<RaydiumPoolNumber, 'Raydium AMM v4' | 'Raydium CPMM' | 'Raydium CLMM'> = {
  1: 'Raydium AMM v4',
  2: 'Raydium CPMM',
  4: 'Raydium CLMM',
};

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
export function putSetOnChain(chain: FakeChain, set: SetRecord, owner: string): void {
  for (const token of set.tokens) {
    chain.owners.set(token.mint, SPL_TOKEN_PROGRAM);
    chain.mints.set(token.mint, { decimals: TEST_TOKEN_DECIMALS, supply: TEST_TOKEN_SUPPLY });
    chain.tokenAccounts.set(tokenAccountAddress(token.mint, owner), TEST_TOKEN_SUPPLY);
    if (token.metadataAccount !== null) {
      chain.owners.set(token.metadataAccount, METAPLEX_METADATA_PROGRAM);
      chain.metadata.set(token.metadataAccount, { mint: token.mint, symbol: token.symbol });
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

/** The system program's address, for the logs of a refusal. */
export const SYSTEM_PROGRAM = '11111111111111111111111111111111';

/**
 * A transaction refused by a JSON-RPC preflight, with its message and logs.
 *
 * It is classified by the same function the real chain module uses, so a
 * whole-run test with this error checks the real too-little-SOL rule.
 */
export function preflightRefusal(message: string, logs: readonly string[] = []): ChainError {
  return new ChainError(message, 'sendTransaction', isInsufficientSolError(message, logs));
}