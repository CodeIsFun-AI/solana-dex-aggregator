import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { encodeBase58 } from '../src/base58.js';
import { ChainError } from '../src/errors.js';
import { TEST_TOKEN_DECIMALS, TEST_TOKEN_SUPPLY, formatSol } from '../src/plan.js';
import { readResultFile, writeResultFile } from '../src/result-file.js';
import {
  ADDRESS,
  FakeChain,
  FIXED_NOW,
  SYSTEM_PROGRAM,
  completeSet,
  folderEnv,
  poolRecord,
  preflightRefusal,
  putSetOnChain,
  removeFolder,
  resultFileOf,
  runTool,
  tempFolder,
  tokenAccountAddress,
  tokenRecord,
} from './harness.js';

const LAMPORTS_PER_SOL = 1_000_000_000n;
const NEEDED = 1_720_000_000n;
const THRESHOLD = NEEDED + 10_000_000n;
/** The cost of the five pools, which this task does not make yet. */
const POOLS_NEEDED = 880_000_000n;
/** The cost of a token after its mint: the metadata and the supply. */
const TOKEN_NEEDED = 140_000_000n;
/** The message of the system program when the payer has too few lamports. */
const CUSTOM_ERROR_0X1 = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
const OTHER_PROGRAM = 'DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav';
const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';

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

/** The public address of the key in the folder. */
function keyAddress(folder: string): string {
  return addressFromKey(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8'));
}

/** A folder with a key and an empty set 1, made by one run of the tool. */
async function folderWithKey(): Promise<string> {
  const folder = newFolder();
  const run = await runTool(folderEnv(folder), [], new FakeChain());
  expect(run.code).toBe(0);
  return folder;
}

/** A folder with a key, an empty set 1, and a chain that has plenty of SOL. */
async function folderWithFundedKey(): Promise<{ folder: string; chain: FakeChain; address: string }> {
  const folder = await folderWithKey();
  const address = keyAddress(folder);
  const chain = new FakeChain();
  chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
  return { folder, chain, address };
}

describe('the run frame (13.7.5)', () => {
  it('stops with the balance message when the key has too little SOL (SOLANADEXA-17 AC 9)', async () => {
    const folder = await folderWithKey();
    const chain = new FakeChain();
    chain.balances.set(keyAddress(folder), 0n);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    // The message gives the public address, the balance, the SOL needed, and the faucet (13.7.6).
    expect(run.err).toContain(keyAddress(folder));
    expect(run.err).toContain('0.000000000 SOL');
    expect(run.err).toContain('1.720000000 SOL');
    expect(run.err).toContain('https://faucet.solana.com');
    expect(run.err).toContain('kept');

    // The result file holds set 1, ready for the next run.
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets).toHaveLength(1);
    expect(result.sets[0]?.number).toBe(1);
    expect(result.sets[0]?.tokens).toEqual([]);
    // Nothing was made on the chain.
    expect(chain.calls.every((call) => !call.startsWith('create'))).toBe(true);
  });

  it('stops one lamport below the cost of what is missing plus 0.01 SOL', async () => {
    const folder = await folderWithKey();
    const chain = new FakeChain();
    chain.balances.set(keyAddress(folder), THRESHOLD - 1n);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('has 1.729999999 SOL');
    expect(run.err).toContain('What is missing needs 1.720000000 SOL');
  });

  it('goes on at exactly the cost of what is missing plus 0.01 SOL', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Missing:');
    // The tokens and the three Raydium pools are made now, so only the Orca
    // and Meteora pools are still missing (0.02 + 0.18 SOL, 13.7.6).
    expect(run.out).toContain('0.200000000 SOL');
  });

  it('makes the six tokens of a new set when the balance is enough (13.7.4)', async () => {
    const { folder, chain } = await folderWithFundedKey();

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 1: 6 of 6 tokens and 3 of 5 pools are made.');
    // The three Raydium pools are made; the Orca and Meteora pools are missing.
    expect(run.out).toContain('Pool 3 Orca Whirlpools');
    expect(run.out).toContain('Pool 5 Meteora DLMM');
    expect(run.out).toContain(path.join(folder, 'sets.json'));

    const result = readResultFile(path.join(folder, 'sets.json'));
    const set = result.sets[0];
    expect(set?.pools.map((pool) => pool.number)).toEqual([1, 2, 4]);
    expect(set?.pools.map((pool) => pool.dex)).toEqual(['Raydium AMM v4', 'Raydium CPMM', 'Raydium CLMM']);
    // Pool 1 has its own OpenBook market; pool 4 has its position.
    expect(set?.pools[0]?.accounts.map((account) => account.name)).toEqual(['market']);
    expect(set?.pools[2]?.accounts.map((account) => account.name)).toEqual(['position']);
    const tokens = set?.tokens ?? [];
    expect(tokens.map((token) => token.symbol)).toEqual(['TST1', 'TST2', 'TST3', 'TST4', 'TST5', 'TST6']);
    for (const token of tokens) {
      expect(token.metadataAccount).not.toBeNull();
    }
    // Each token is a 6-decimal mint with a supply of 1,000,000,000 tokens.
    expect(chain.mints.size).toBe(6);
    for (const mint of chain.mints.values()) {
      expect(mint.decimals).toBe(TEST_TOKEN_DECIMALS);
      expect(mint.supply).toBe(TEST_TOKEN_SUPPLY);
      expect(typeof mint.supply).toBe('bigint');
    }
  });

  it('counts the stock of --wallet in what is needed', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);

    // 1.72 SOL plus the stock of 0.02 SOL is more than the balance has.
    const run = await runTool(folderEnv(folder), ['--wallet', ADDRESS.token1], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('1.740000000 SOL');
  });

  it('stops when a saved account is gone from the chain (13.7.5)', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    chain.owners.delete(set.tokens[2]?.mint as string);
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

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
    const address = keyAddress(folder);
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    chain.owners.set(set.pools[0]?.address as string, '11111111111111111111111111111111');
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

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
    const address = keyAddress(folder);
    const set = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    chain.balances.set(address, 1n * LAMPORTS_PER_SOL);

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
    const address = keyAddress(folder);
    const first = completeSet(1);
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([first]));
    const chain = new FakeChain();
    putSetOnChain(chain, first, address);
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), ['--new-set'], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 2: 6 of 6 tokens and 3 of 5 pools are made.');
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets).toHaveLength(2);
    expect(result.sets[0]).toEqual(first);
    expect(result.sets[1]?.number).toBe(2);
    expect(result.sets[1]?.tokens).toHaveLength(6);
    // The older set is not read on the chain.
    expect(chain.calls.some((call) => call.includes(String((first.tokens[0] as { mint: string }).mint)))).toBe(false);
  });

  it('stops when the result file is broken, before any chain call', async () => {
    const folder = await folderWithKey();
    writeFileSync(path.join(folder, 'sets.json'), 'not json');
    const chain = new FakeChain();

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Result file not valid');
    expect(run.err).toContain('not JSON');
    expect(chain.calls).toEqual([]);
    expect(existsSync(path.join(folder, 'sets.json'))).toBe(true);
  });
});

describe('the Raydium pool step (SOLANADEXA-17 AC 6, AC 7, AC 9)', () => {
  /** The system program's logs of a refusal for too few lamports. */
  function insufficientLogs(): string[] {
    return [
      `Program ${SYSTEM_PROGRAM} invoke [1]`,
      'Program log: Transfer: insufficient lamports 100, need 200000',
      `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
    ];
  }

  it('makes pools 1, 2, and 4 only, each with its extra accounts (13.7.4)', async () => {
    const { folder, chain } = await folderWithFundedKey();

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    // This task makes the three Raydium pools; Orca and Meteora come later.
    expect(chain.calls.filter((call) => call.startsWith('createRaydiumPool '))).toEqual([
      expect.stringMatching(/^createRaydiumPool 1 /),
      expect.stringMatching(/^createRaydiumPool 2 /),
      expect.stringMatching(/^createRaydiumPool 4 /),
    ]);
    const set = readResultFile(path.join(folder, 'sets.json')).sets[0];
    expect(set?.pools.map((pool) => pool.number)).toEqual([1, 2, 4]);
    const pool1 = set?.pools[0];
    expect(pool1?.accounts).toHaveLength(1);
    expect(pool1?.accounts[0]?.name).toBe('market');
    expect(pool1?.accounts[0]?.program).toBe('EoTcMgcDRTJVZDMZWBoU6rhYHZfkNTVEAfz3uUJRcYGj');
    const pool4 = set?.pools[2];
    expect(pool4?.accounts).toHaveLength(1);
    expect(pool4?.accounts[0]?.name).toBe('position');
    const position = pool4?.accounts[0]?.address as string;
    expect(chain.owners.get(position)).toBe('DRayAUgENGQBKVaX8owNhgzkEDyoHTGVEGHVJT1E9pfH');
  });

  it('makes nothing new on a second run and changes no pool (AC 7, PD-38)', async () => {
    const { folder, chain } = await folderWithFundedKey();
    expect((await runTool(folderEnv(folder), [], chain)).code).toBe(0);
    const afterFirst = readResultFile(path.join(folder, 'sets.json'));
    const poolAddresses = afterFirst.sets[0]?.pools.map((pool) => pool.address);

    const callsBefore = chain.calls.length;
    const secondRun = await runTool(folderEnv(folder), [], chain);

    expect(secondRun.code).toBe(0);
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('createRaydiumPool '))).toEqual([]);
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('openClmmPosition '))).toEqual([]);
    const afterSecond = readResultFile(path.join(folder, 'sets.json'));
    expect(afterSecond).toEqual(afterFirst);
    expect(afterSecond.sets[0]?.pools.map((pool) => pool.address)).toEqual(poolAddresses);
  });

  it('makes only the missing position of an existing CLMM pool (13.7.5)', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const fourWithoutPosition = { ...poolRecord(4), accounts: [] };
    const set = {
      ...completeSet(1),
      pools: [poolRecord(1), poolRecord(2), fourWithoutPosition],
    };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(chain.calls.filter((call) => call.startsWith('createRaydiumPool '))).toEqual([]);
    const opened = chain.calls.filter((call) => call.startsWith('openClmmPosition '));
    expect(opened).toHaveLength(1);
    expect(opened[0]).toContain(ADDRESS.pool4);
    const saved = readResultFile(path.join(folder, 'sets.json')).sets[0]?.pools.find((pool) => pool.number === 4);
    expect(saved?.address).toBe(ADDRESS.pool4);
    expect(saved?.accounts.map((account) => account.name)).toEqual(['position']);
  });

  it('keeps the pools it made when it stops, and a later run makes only the rest (AC 9)', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createRaydiumPool',
      at: 2,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const stopped = await runTool(folderEnv(folder), [], chain);

    expect(stopped.code).toBe(1);
    // The too-little-SOL stop of 13.7.6, with the cost of what is still missing.
    expect(stopped.err).toContain(`The setup key ${address} has`);
    expect(stopped.err).toContain('https://faucet.solana.com');
    expect(stopped.err).toContain('kept');
    const afterStop = readResultFile(path.join(folder, 'sets.json')).sets[0];
    expect(afterStop?.pools.map((pool) => pool.number)).toEqual([1]);
    const pool1Address = afterStop?.pools[0]?.address;

    chain.failCall = null;
    const callsBefore = chain.calls.length;
    const wentOn = await runTool(folderEnv(folder), [], chain);

    expect(wentOn.code).toBe(0);
    // Pool 1 is skipped; only pools 2 and 4 are made.
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('createRaydiumPool '))).toEqual([
      expect.stringMatching(/^createRaydiumPool 2 /),
      expect.stringMatching(/^createRaydiumPool 4 /),
    ]);
    const pools = readResultFile(path.join(folder, 'sets.json')).sets[0]?.pools ?? [];
    expect(pools.find((pool) => pool.number === 1)?.address).toBe(pool1Address);
  });
});

describe('the whole file is checked before any set is chosen or saved (13.7.5)', () => {
  /** A valid set of the harness, as plain data that a test can change. */
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  function setCopy(number = 1): any {
    return structuredClone(completeSet(number));
  }

  /** Writes a file and returns its bytes, for the "unchanged" check. */
  function writeFile(folder: string, value: unknown): Buffer {
    const filePath = path.join(folder, 'sets.json');
    writeFileSync(filePath, `${JSON.stringify(value, null, 2)}\n`);
    return readFileSync(filePath);
  }

  const probes = [
    {
      name: 'a pool record with no accounts list',
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      make: (set: any) => {
        delete set.pools[0].accounts;
        return { version: 1, sets: [set] };
      },
      where: 'set 1, pool record 1',
      field: 'accounts',
    },
    {
      name: 'the token record { "symbol": "X" }',
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      make: (set: any) => {
        set.tokens = [{ symbol: 'X' }];
        return { version: 1, sets: [set] };
      },
      where: 'set 1, token record X',
      field: 'mint',
    },
    {
      name: 'a pool with the dex name Raydium AMM v5',
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      make: (set: any) => {
        set.pools[0].dex = 'Raydium AMM v5';
        return { version: 1, sets: [set] };
      },
      where: 'set 1, pool record 1',
      field: 'dex',
    },
    {
      name: 'a field that is not in the table',
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      make: (set: any) => {
        set.tokens[0].note = 'made by hand';
        return { version: 1, sets: [set] };
      },
      where: 'set 1, token record TST1',
      field: 'note',
    },
    {
      name: 'two sets with the same number',
      make: (set: unknown) => ({ version: 1, sets: [set, structuredClone(set)] }),
      where: 'set 1',
      field: 'number',
    },
  ];

  for (const probe of probes) {
    it(`stops with the Result file not valid message for ${probe.name}`, async () => {
      const folder = await folderWithKey();
      const before = writeFile(folder, probe.make(setCopy()));
      const chain = new FakeChain();

      const run = await runTool(folderEnv(folder), [], chain);

      expect(run.code).toBe(1);
      expect(run.err).toContain('Result file not valid');
      expect(run.err).toContain(probe.where);
      expect(run.err).toContain(`"${probe.field}"`);
      // A problem of the file form never ends in "Set broken", which asks for a new set.
      expect(run.err).not.toContain('Set 1 is broken');
      // No chain call: the file check is before the chain and before any set is chosen.
      expect(chain.calls).toEqual([]);
      // The file is unchanged, byte for byte.
      expect(readFileSync(path.join(folder, 'sets.json'))).toEqual(before);
    });
  }

  it('stops on a broken record in a set the run does not work on', async () => {
    const folder = await folderWithKey();
    const first = setCopy(1);
    const second = setCopy(2);
    second.tokens[0].mint = 'nope';
    const before = writeFile(folder, { version: 1, sets: [first, second] });
    const chain = new FakeChain();

    // A plain run works on set 1, but the file is checked whole.
    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Result file not valid');
    expect(run.err).toContain('set 2');
    expect(run.err).toContain('token record TST1');
    expect(run.err).toContain('"mint"');
    expect(chain.calls).toEqual([]);
    expect(readFileSync(path.join(folder, 'sets.json'))).toEqual(before);
  });

  it('chooses and saves no set for --new-set when the file is not valid', async () => {
    const folder = await folderWithKey();
    const set = setCopy();
    delete set.pools[0].accounts;
    const before = writeFile(folder, { version: 1, sets: [set] });
    const chain = new FakeChain();

    const run = await runTool(folderEnv(folder), ['--new-set'], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Result file not valid');
    // No set 2 was added: the file is unchanged, byte for byte.
    expect(readFileSync(path.join(folder, 'sets.json'))).toEqual(before);
    expect(chain.calls).toEqual([]);
  });
});

describe('the token step (SOLANADEXA-17 AC 6, AC 7, AC 9, AC 11)', () => {
  it('skips the tokens that exist and makes only the missing ones (AC 7)', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const firstTwo = {
      ...completeSet(1),
      tokens: [tokenRecord(0), tokenRecord(1)],
      // No anchor yet: the set has no TST3 token record (13.7.5).
      anchor: null,
      pools: [],
    };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([firstTwo]));
    const chain = new FakeChain();
    putSetOnChain(chain, firstTwo, address);
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    // Only four mints are made: TST3 to TST6.
    expect(chain.calls.filter((call) => call.startsWith('createMint '))).toHaveLength(4);
    const result = readResultFile(path.join(folder, 'sets.json'));
    const tokens = result.sets[0]?.tokens ?? [];
    expect(tokens).toHaveLength(6);
    expect(tokens[0]).toEqual(tokenRecord(0));
    expect(tokens[1]).toEqual(tokenRecord(1));
  });

  it('makes nothing new on a second run and changes no token (AC 7)', async () => {
    const { folder, chain } = await folderWithFundedKey();

    const firstRun = await runTool(folderEnv(folder), [], chain);
    expect(firstRun.code).toBe(0);
    const afterFirst = readResultFile(path.join(folder, 'sets.json'));
    const made = afterFirst.sets[0]?.tokens ?? [];
    expect(made).toHaveLength(6);

    const callsBefore = chain.calls.length;
    const secondRun = await runTool(folderEnv(folder), [], chain);

    expect(secondRun.code).toBe(0);
    // No token was made or changed on the second run.
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('create'))).toEqual([]);
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    expect(readResultFile(path.join(folder, 'sets.json'))).toEqual(afterFirst);
  });

  it('keeps what it made when it stops, and a later run makes only the rest (AC 9)', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    // The third mint fails because the key has too little SOL for it.
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: new ChainError('The transaction failed: insufficient lamports.', 'sendTransaction', true),
    };

    const stopped = await runTool(folderEnv(folder), [], chain);

    expect(stopped.code).toBe(1);
    expect(stopped.err).toContain(address);
    expect(stopped.err).toContain('https://faucet.solana.com');
    expect(stopped.err).toContain('kept');

    const afterStop = readResultFile(path.join(folder, 'sets.json'));
    const saved = afterStop.sets[0]?.tokens ?? [];
    expect(saved.map((token) => token.symbol)).toEqual(['TST1', 'TST2']);
    const savedMints = saved.map((token) => token.mint);

    // The next run goes on from there and makes only TST3 to TST6.
    chain.failCall = null;
    const wentOn = await runTool(folderEnv(folder), [], chain);

    expect(wentOn.code).toBe(0);
    const afterGoOn = readResultFile(path.join(folder, 'sets.json'));
    const tokens = afterGoOn.sets[0]?.tokens ?? [];
    expect(tokens).toHaveLength(6);
    expect(tokens.slice(0, 2).map((token) => token.mint)).toEqual(savedMints);
  });

  it('makes the metadata and supply of a token whose mint was saved before a stop', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    // A run stopped after the mint of TST1 was saved, before its metadata.
    const stoppedSet = {
      number: 1,
      madeAt: new Date(FIXED_NOW).toISOString(),
      anchor: null,
      tokens: [{ symbol: 'TST1' as const, mint: ADDRESS.token1, metadataAccount: null }],
      pools: [],
      stock: [],
    };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([stoppedSet]));

    const chain = new FakeChain();
    chain.owners.set(ADDRESS.token1, 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
    chain.mints.set(ADDRESS.token1, { decimals: 6, supply: 0n });
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    // The mint is not made again.
    expect(chain.calls.filter((call) => call.startsWith('createMint '))).toHaveLength(5);
    const after = readResultFile(path.join(folder, 'sets.json'));
    const first = after.sets[0]?.tokens[0];
    expect(first?.mint).toBe(ADDRESS.token1);
    expect(first?.metadataAccount).not.toBeNull();
    expect(chain.mints.get(ADDRESS.token1)?.supply).toBe(TEST_TOKEN_SUPPLY);
  });
});

/** SOLANADEXA-17 AC 9 through a transaction that failed for too little SOL. */
describe('the too-little-SOL stop of a failed step (SOLANADEXA-17 AC 9, 13.7.6)', () => {
  /** What is still missing after the first two tokens are made: four tokens and five pools. */
  const NEEDED_AFTER_TWO_TOKENS = 4n * TOKEN_NEEDED + POOLS_NEEDED;

  /** The system program's logs of a refusal for too few lamports. */
  function insufficientLogs(): string[] {
    return [
      `Program ${SYSTEM_PROGRAM} invoke [1]`,
      'Program log: Transfer: insufficient lamports 100, need 200000',
      `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
    ];
  }

  it('stops with the too-little-SOL message when the logs say insufficient lamports', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain(`The setup key ${address} has ${formatSol(THRESHOLD)} SOL`);
    expect(run.err).toContain(`What is missing needs ${formatSol(NEEDED_AFTER_TWO_TOKENS)} SOL`);
    expect(run.err).toContain('https://faucet.solana.com');
    expect(run.err).toContain('kept');
    expect(run.err).not.toContain('The step "making the tokens');

    // What was made before the failure is saved, and nothing after it is made.
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets[0]?.tokens.map((token) => token.symbol)).toEqual(['TST1', 'TST2']);
    expect(chain.calls.filter((call) => call.startsWith('createMint '))).toHaveLength(2);
    // The stop read the balance again, after the run's first balance check.
    expect(chain.calls.filter((call) => call.startsWith('getBalance '))).toHaveLength(2);
  });

  it('stops with the same message when the text is only in the error message', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(`${CUSTOM_ERROR_0X1}: insufficient lamports 100, need 200000`),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain(`The setup key ${address} has ${formatSol(THRESHOLD)} SOL`);
    expect(run.err).toContain(`What is missing needs ${formatSol(NEEDED_AFTER_TWO_TOKENS)} SOL`);
    expect(run.err).not.toContain('The step "making the tokens');
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets[0]?.tokens.map((token) => token.symbol)).toEqual(['TST1', 'TST2']);
  });

  it('shows the balance read at the stop, after the SOL the run already spent', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    const afterSpend = 900_000_000n;
    let mints = 0;
    chain.afterLockCheck = (method) => {
      if (method === 'createMint') {
        mints += 1;
        if (mints === 3) {
          chain.balances.set(address, afterSpend);
        }
      }
    };
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    // The balance is the one after the two tokens already made, not the one from before the run.
    expect(run.err).toContain(`has ${formatSol(afterSpend)} SOL`);
    expect(run.err).not.toContain(`${formatSol(THRESHOLD)} SOL`);
  });

  it('gives the cost of what is still missing, not the cost of the whole set', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.err).toContain(`What is missing needs ${formatSol(NEEDED_AFTER_TWO_TOKENS)} SOL`);
    expect(run.err).not.toContain(`needs ${formatSol(NEEDED)} SOL`);
    expect(NEEDED_AFTER_TWO_TOKENS).not.toBe(NEEDED);
  });

  it('keeps what it made, and a later run makes only the rest (AC 9)', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const stopped = await runTool(folderEnv(folder), [], chain);
    expect(stopped.code).toBe(1);
    const saved = readResultFile(path.join(folder, 'sets.json')).sets[0]?.tokens ?? [];
    expect(saved.map((token) => token.symbol)).toEqual(['TST1', 'TST2']);
    const savedMints = saved.map((token) => token.mint);

    chain.failCall = null;
    const callsBefore = chain.calls.length;
    const wentOn = await runTool(folderEnv(folder), [], chain);

    expect(wentOn.code).toBe(0);
    // Only the four missing tokens are made; the two saved ones are not touched.
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('createMint '))).toHaveLength(4);
    const tokens = readResultFile(path.join(folder, 'sets.json')).sets[0]?.tokens ?? [];
    expect(tokens).toHaveLength(6);
    expect(tokens.slice(0, 2).map((token) => token.mint)).toEqual(savedMints);
  });

  it('gives the "chain call failed" message for 0x1 from a program that is not the system program', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, [`Program ${OTHER_PROGRAM} failed: custom program error: 0x1`]),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('The step "making the tokens of set 1" failed on devnet');
    expect(run.err).not.toContain('What is missing needs');
    expect(run.err).not.toContain('https://faucet.solana.com');
  });

  it('gives the "chain call failed" message for SPL Token saying insufficient funds', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failCall = {
      method: 'createMint',
      at: 3,
      // Too few tokens, not too little SOL: SPL Token's own 0x1 (InsufficientFunds).
      error: preflightRefusal(CUSTOM_ERROR_0X1, [
        `Program ${TOKEN_PROGRAM} invoke [1]`,
        'Program log: Error: insufficient funds',
        `Program ${TOKEN_PROGRAM} failed: custom program error: 0x1`,
      ]),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('The step "making the tokens of set 1" failed on devnet');
    expect(run.err).not.toContain('What is missing needs');
    expect(run.err).not.toContain('https://faucet.solana.com');
  });

  it('still stops for too little SOL when the second balance read fails', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    chain.balances.set(address, THRESHOLD);
    chain.failBalanceAt = {
      at: 2,
      error: new ChainError('getBalance failed after 5 tries: HTTP 429.', 'getBalance'),
    };
    chain.failCall = {
      method: 'createMint',
      at: 3,
      error: preflightRefusal(CUSTOM_ERROR_0X1, insufficientLogs()),
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    // The last balance the run knows is shown, with a note that it may be older.
    expect(run.err).toContain(`has ${formatSol(THRESHOLD)} SOL`);
    expect(run.err).toContain('may be older');
    expect(run.err).toContain(`What is missing needs ${formatSol(NEEDED_AFTER_TWO_TOKENS)} SOL`);
    expect(run.err).toContain('kept');
    const result = readResultFile(path.join(folder, 'sets.json'));
    expect(result.sets[0]?.tokens.map((token) => token.symbol)).toEqual(['TST1', 'TST2']);
  });
});

/** The base58 address of a key file's text. */
function addressFromKey(keyText: string): string {
  const bytes = JSON.parse(keyText) as number[];
  return encodeBase58(Uint8Array.from(bytes.slice(32)));
}

describe('the supply of a token (13.7.5, Review finding R1-1 of SOLANADEXA-93)', () => {
  /** 1,000,000,000 tokens with 6 decimals, in base units. */
  const FULL_SUPPLY = 1_000_000_000_000_000n;
  /** 1,000,000 tokens with 6 decimals, in base units. */
  const ONE_MILLION_TOKENS = 1_000_000_000_000n;

  /** Takes `amount` base units out of the key's token account, as a pool or the stock would. */
  function spendTokenAccount(chain: FakeChain, mint: string, owner: string, amount: bigint): void {
    const address = tokenAccountAddress(mint, owner);
    const before = chain.tokenAccounts.get(address);
    if (before === undefined) {
      throw new Error(`The key has no token account for ${mint}.`);
    }
    chain.tokenAccounts.set(address, before - amount);
  }

  it('mints nothing when a token left the key token account after the first run (R1-1 probe)', async () => {
    expect(TEST_TOKEN_SUPPLY).toBe(FULL_SUPPLY);
    const { folder, chain, address } = await folderWithFundedKey();
    const resultPath = path.join(folder, 'sets.json');

    const firstRun = await runTool(folderEnv(folder), [], chain);
    expect(firstRun.code).toBe(0);
    const afterFirst = readFileSync(resultPath, 'utf8');
    const set = readResultFile(resultPath).sets[0];
    const tst1 = set?.tokens.find((token) => token.symbol === 'TST1');
    expect(tst1).toBeDefined();

    // The Reviewer's probe: 1,000,000 TST1 leave the key's token account.
    spendTokenAccount(chain, tst1?.mint as string, address, ONE_MILLION_TOKENS);

    const callsBefore = chain.calls.length;
    const secondRun = await runTool(folderEnv(folder), [], chain);

    expect(secondRun.code).toBe(0);
    // No transaction is sent, and the result file does not change by one byte.
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('create'))).toEqual([]);
    expect(readFileSync(resultPath, 'utf8')).toBe(afterFirst);
    // Every mint supply is still exactly 1,000,000,000 tokens.
    expect(chain.mints.size).toBe(6);
    for (const mint of chain.mints.values()) {
      expect(mint.supply).toBe(FULL_SUPPLY);
    }
  });

  it('mints nothing when every key token account was partly spent, one of them to 0', async () => {
    const { folder, chain, address } = await folderWithFundedKey();
    const resultPath = path.join(folder, 'sets.json');

    const firstRun = await runTool(folderEnv(folder), [], chain);
    expect(firstRun.code).toBe(0);
    const afterFirst = readFileSync(resultPath, 'utf8');
    const set = readResultFile(resultPath).sets[0];
    const tokens = set?.tokens ?? [];
    expect(tokens).toHaveLength(6);

    for (const [index, token] of tokens.entries()) {
      // The third token account holds 0; the others lost 1,000,000 tokens.
      spendTokenAccount(chain, token.mint, address, index === 2 ? FULL_SUPPLY : ONE_MILLION_TOKENS);
    }

    const callsBefore = chain.calls.length;
    const secondRun = await runTool(folderEnv(folder), [], chain);

    expect(secondRun.code).toBe(0);
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    expect(readFileSync(resultPath, 'utf8')).toBe(afterFirst);
    for (const mint of chain.mints.values()) {
      expect(mint.supply).toBe(FULL_SUPPLY);
    }
  });

  it('does not mint a token whose supply is above 1,000,000,000 tokens, and leaves it as it is', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const set = { ...completeSet(1), anchor: null, pools: [] };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    const tst1 = set.tokens[0] as { mint: string };
    const above = FULL_SUPPLY + ONE_MILLION_TOKENS;
    chain.mints.set(tst1.mint, { decimals: TEST_TOKEN_DECIMALS, supply: above });
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(chain.calls.filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    expect(chain.mints.get(tst1.mint)?.supply).toBe(above);
  });

  it('gives a mint with no supply yet exactly 1,000,000,000 tokens in the key token account', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    // A run stopped after the mint of TST1 and its metadata was saved.
    const set = { ...completeSet(1), anchor: null, pools: [] };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    const mint = (set.tokens[0] as { mint: string }).mint;
    chain.mints.set(mint, { decimals: TEST_TOKEN_DECIMALS, supply: 0n });
    chain.tokenAccounts.delete(tokenAccountAddress(mint, address));
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(chain.calls.filter((call) => call.startsWith('mintSupply'))).toEqual([
      `mintSupply ${mint} ${FULL_SUPPLY.toString()}`,
    ]);
    expect(chain.mints.get(mint)?.supply).toBe(FULL_SUPPLY);
    expect(chain.tokenAccounts.get(tokenAccountAddress(mint, address))).toBe(FULL_SUPPLY);
  });

  it('mints only the difference when a mint has part of its supply', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const set = { ...completeSet(1), anchor: null, pools: [] };
    writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));
    const chain = new FakeChain();
    putSetOnChain(chain, set, address);
    const tst1 = set.tokens[0] as { mint: string };
    const part = 400_000_000_000_000n;
    chain.mints.set(tst1.mint, { decimals: TEST_TOKEN_DECIMALS, supply: part });
    chain.tokenAccounts.set(tokenAccountAddress(tst1.mint, address), part);
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(chain.calls.filter((call) => call.startsWith('mintSupply'))).toEqual([
      `mintSupply ${tst1.mint} ${(FULL_SUPPLY - part).toString()}`,
    ]);
    expect(chain.mints.get(tst1.mint)?.supply).toBe(FULL_SUPPLY);
    expect(chain.tokenAccounts.get(tokenAccountAddress(tst1.mint, address))).toBe(FULL_SUPPLY);
  });

  it('needs the same SOL when the key token accounts were partly spent (13.7.6)', async () => {
    const { folder, chain, address } = await folderWithFundedKey();

    const firstRun = await runTool(folderEnv(folder), [], chain);
    expect(firstRun.code).toBe(0);
    const set = readResultFile(path.join(folder, 'sets.json')).sets[0];
    for (const token of set?.tokens ?? []) {
      spendTokenAccount(chain, token.mint, address, ONE_MILLION_TOKENS);
    }

    // Only pools 3 and 5 are missing after the first run: 0.20 SOL, plus the
    // 0.01 SOL spare.
    const ORCA_AND_METEORA_NEEDED = 200_000_000n;
    chain.balances.set(address, ORCA_AND_METEORA_NEEDED + 10_000_000n);

    const callsBefore = chain.calls.length;
    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('0.200000000 SOL');
    expect(run.out).not.toContain('token with its metadata and supply');
    expect(chain.calls.slice(callsBefore).filter((call) => call.startsWith('mintSupply'))).toEqual([]);
  });
});
