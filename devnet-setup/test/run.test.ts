import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { encodeBase58 } from '../src/base58.js';
import { ChainError } from '../src/errors.js';
import { readResultFile, writeResultFile } from '../src/result-file.js';
import {
  ADDRESS,
  FakeChain,
  FIXED_NOW,
  completeSet,
  folderEnv,
  putSetOnChain,
  removeFolder,
  resultFileOf,
  runTool,
  tempFolder,
} from './harness.js';

const LAMPORTS_PER_SOL = 1_000_000_000n;
const NEEDED = 1_720_000_000n;
const THRESHOLD = NEEDED + 10_000_000n;

const folders: string[] = [];

function newFolder(): string {
  const folder = tempFolder();
  folders.push(folder);
  return folder;
}

afterEach(() => {
  for (const folder of folders.splice(0)) {
    removeFolder(folder);
  }
});

/** A folder with a key and an empty set 1, made by one run of the tool. */
async function folderWithKey(): Promise<string> {
  const folder = newFolder();
  const run = await runTool(folderEnv(folder), [], new FakeChain());
  expect(run.code).toBe(0);
  return folder;
}

describe('the run frame (13.7.5)', () => {
  it('stops with the balance message when the key has too little SOL (SOLANADEXA-17 AC 9)', async () => {
    const folder = await folderWithKey();
    const first = readFileSync(path.join(folder, 'devnet-key.json'), 'utf8');
    const chain = new FakeChain();
    chain.balances.set(addressFromKey(first), 0n);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    // The message gives the public address, the balance, the SOL needed, and the faucet (13.7.6).
    expect(run.err).toContain(addressFromKey(first));
    expect(run.err).toContain('0.000000000 SOL');
    expect(run.err).toContain('1.720000000 SOL');
    expect(run.err).toContain('https://faucet.solana.com');
    expect(run.err).toContain('kept');

    // The result file holds set 1, ready for the next run.
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets).toHaveLength(1);
    expect(result.sets[0]?.number).toBe(1);
    expect(result.sets[0]?.tokens).toEqual([]);
  });

  it('stops one lamport below the cost of what is missing plus 0.01 SOL', async () => {
    const folder = await folderWithKey();
    const address = addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8'));
    const chain = new FakeChain();
    chain.balances.set(address, THRESHOLD - 1n);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('has 1.729999999 SOL');
    expect(run.err).toContain('What is missing needs 1.720000000 SOL');
  });

  it('goes on at exactly the cost of what is missing plus 0.01 SOL', async () => {
    const folder = await folderWithKey();
    const address = addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8'));
    const chain = new FakeChain();
    chain.balances.set(address, THRESHOLD);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Missing:');
    expect(run.out).toContain('1.720000000 SOL');
  });

  it('lists the missing parts of a new set when the balance is enough', async () => {
    const folder = await folderWithKey();
    const address = addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8'));
    const chain = new FakeChain();
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 1: 0 of 6 tokens and 0 of 5 pools are made.');
    for (const symbol of ['TST1', 'TST2', 'TST3', 'TST4', 'TST5', 'TST6']) {
      expect(run.out).toContain(symbol);
    }
    for (const dex of ['Raydium AMM v4', 'Raydium CPMM', 'Orca Whirlpools', 'Raydium CLMM', 'Meteora DLMM']) {
      expect(run.out).toContain(dex);
    }
    expect(run.out).toContain(path.join(folder, 'sets.json'));
  });

  it('counts the stock of --wallet in what is needed', async () => {
    const folder = await folderWithKey();
    const address = addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8'));
    const chain = new FakeChain();
    chain.balances.set(address, THRESHOLD);

    // 2.56 SOL plus the stock of 0.02 SOL is more than the balance has.
    const run = await runTool(folderEnv(folder), ['--wallet', ADDRESS.token1], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('1.740000000 SOL');
  });

  it('stops when a saved account is gone from the chain (13.7.5)', async () => {
    const folder = await folderWithKey();
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set);
    chain.owners.delete(set.tokens[2]?.mint as string);
    chain.balances.set(addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')), 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Set 1 is broken');
    expect(run.err).toContain('mint of TST3');
    expect(run.err).toContain('--new-set');
    // The balance is not read: the set is checked first.
    expect(chain.calls.every((call) => call.startsWith('getAccountInfo '))).toBe(true);
  });

  it('stops when a saved account has another owner program', async () => {
    const folder = await folderWithKey();
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set);
    chain.owners.set(set.pools[0]?.address as string, '11111111111111111111111111111111');
    chain.balances.set(addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')), 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Set 1 is broken');
    expect(run.err).toContain('pool 1 account');
    expect(run.err).toContain('11111111111111111111111111111111');
  });

  it('names the failed step when the chain does not answer after every try', async () => {
    const folder = await folderWithKey();
    const chain = new FakeChain();
    chain.failBalanceWith = new ChainError('getBalance failed after 5 tries: HTTP 429.', 'getBalance');

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('reading the balance of the setup key');
    expect(run.err).toContain('goes on from there');
  });

  it('checks the options before any chain call (13.7.1)', async () => {
    const folder = await folderWithKey();
    const chain = new FakeChain();

    const unknownSet = await runTool(folderEnv(folder), ['--set', '3'], chain);
    expect(unknownSet.code).toBe(1);
    expect(unknownSet.err).toContain('--set 3');
    expect(chain.calls).toEqual([]);

    const wrongWallet = await runTool(folderEnv(folder), ['--wallet', 'nope'], chain);
    expect(wrongWallet.code).toBe(1);
    expect(chain.calls).toEqual([]);

    const wrongRpc = await runTool(folderEnv(folder), ['--rpc', 'ws://api.devnet.solana.com'], chain);
    expect(wrongRpc.code).toBe(1);
    expect(chain.calls).toEqual([]);
  });

  it('prints the summary of a complete set and the next step (13.7.6)', async () => {
    const folder = await folderWithKey();
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set);
    chain.balances.set(addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')), 1n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 1 is complete.');
    expect(run.out).toContain('Anchor token: TST3');
    expect(run.out).toContain(`Anchor token: TST3 (${ADDRESS.token3})`);
    expect(run.out).toContain('dexagg.pricing.usd-anchor-mints');
    expect(run.out).toContain('application-devnet.yml');
    expect(run.out).toContain('profile devnet');
    for (const token of set.tokens) {
      expect(run.out).toContain(`${token.symbol} ${token.mint}`);
    }
    for (const pool of set.pools) {
      expect(run.out).toContain(pool.address);
    }
  });

  it('makes a new set with --new-set and leaves the older set as it was (AC 8, 13.7.5)', async () => {
    const folder = await folderWithKey();
    const first = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([first]));
    const chain = new FakeChain();
    putSetOnChain(chain, first);
    chain.balances.set(addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')), 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), ['--new-set'], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 2: 0 of 6 tokens and 0 of 5 pools are made.');
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets).toHaveLength(2);
    expect(result.sets[0]).toEqual(first);
    expect(result.sets[1]?.number).toBe(2);
    // The older set is not read on the chain.
    expect(chain.calls.some((call) => call.includes(String((first.tokens[0] as { mint: string }).mint)))).toBe(false);
  });

  it('stops when the result file is broken, before any chain call', async () => {
    const folder = await folderWithKey();
    writeFileSync(path.join(folder, 'sets.json'), 'not json');
    const chain = new FakeChain();

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('not a result file');
    expect(chain.calls).toEqual([]);
    expect(existsSync(path.join(folder, 'sets.json'))).toBe(true);
  });
});

/** The base58 address of a key file's text. */
function addressFromKey(keyText: string): string {
  const bytes = JSON.parse(keyText) as number[];
  return encodeBase58(Uint8Array.from(bytes.slice(32)));
}