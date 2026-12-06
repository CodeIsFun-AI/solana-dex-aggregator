import { readFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { readKeyFile } from '../src/key.js';
import { readResultFile, writeResultFile, type PoolRecord, type SetRecord } from '../src/result-file.js';
import {
  ADDRESS,
  FakeChain,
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
} from './harness.js';

const LAMPORTS_PER_SOL = 1_000_000_000n;
const CUSTOM_ERROR_0X1 =
  'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';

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

interface FundedFolder {
  readonly folder: string;
  readonly chain: FakeChain;
  readonly address: string;
}

/** A key folder, a result file that holds the set, and plenty of SOL. */
async function folderWith(set: SetRecord, withChain: (chain: FakeChain, address: string) => void): Promise<FundedFolder> {
  const folder = newFolder();
  const first = await runTool(folderEnv(folder), [], new FakeChain());
  expect(first.code).toBe(0);

  const address = readKeyFile(path.join(folder, 'devnet-key.json')).address;
  writeResultFile(path.join(folder, 'sets.json'), resultFileOf([set]));

  const chain = new FakeChain();
  chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
  withChain(chain, address);
  return { folder, chain, address };
}

/** The set of the result file. */
function savedSet(folder: string): SetRecord {
  const set = readResultFile(path.join(folder, 'sets.json')).sets[0];
  expect(set).toBeDefined();
  return set as SetRecord;
}

/** The pool record of a number, or undefined. */
function poolOf(set: SetRecord, number: number): PoolRecord | undefined {
  return set.pools.find((pool) => pool.number === number);
}

describe('the Orca and Meteora pools (SOLANADEXA-17 AC 6, AC 7, 13.7.4)', () => {
  it('makes pools 3 and 5 with their positions when the tokens exist', async () => {
    const set = { ...completeSet(1), pools: [] };
    const { folder, chain } = await folderWith(set, (fake, owner) => {
      putSetOnChain(fake, set, owner);
    });

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 1: 6 of 6 tokens and 2 of 5 pools are made.');

    const saved = savedSet(folder);
    expect(saved.pools.map((pool) => pool.number)).toEqual([3, 5]);

    const orca = poolOf(saved, 3) as PoolRecord;
    expect(orca.dex).toBe('Orca Whirlpools');
    expect(orca.symbolA).toBe('TST3');
    expect(orca.symbolB).toBe('TST4');
    expect(orca.address).toBe(ADDRESS.pool3);
    expect(orca.accounts).toEqual([
      {
        name: 'position',
        address: ADDRESS.position2,
        program: 'whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc',
      },
    ]);

    const dlmm = poolOf(saved, 5) as PoolRecord;
    expect(dlmm.dex).toBe('Meteora DLMM');
    expect(dlmm.symbolA).toBe('TST5');
    expect(dlmm.symbolB).toBe('TST6');
    expect(dlmm.address).toBe(ADDRESS.pool5);
    expect(dlmm.accounts).toEqual([
      {
        name: 'position',
        address: ADDRESS.position3,
        program: 'LBUZKhRxPF3XUpBCjp4YzTKgLccjZhTSDM9YuVaPwxo',
      },
    ]);

    // The pool and its position are made in the order the run makes them.
    const made = chain.calls.filter((call) => /^(create|open)(Orca|Meteora)/.test(call));
    expect(made.map((call) => call.split(' ')[0])).toEqual([
      'createOrcaPool',
      'openOrcaPosition',
      'createMeteoraPool',
      'openMeteoraPosition',
    ]);
  });

  it('makes no pool on a second run and changes nothing (AC 7)', async () => {
    const set = { ...completeSet(1), pools: [] };
    const { folder, chain } = await folderWith(set, (fake, owner) => {
      putSetOnChain(fake, set, owner);
    });
    const first = await runTool(folderEnv(folder), [], chain);
    expect(first.code).toBe(0);

    const before = readFileSync(path.join(folder, 'sets.json'), 'utf8');
    const callsBefore = chain.calls.length;
    const second = await runTool(folderEnv(folder), [], chain);

    expect(second.code).toBe(0);
    expect(chain.calls.slice(callsBefore).filter((call) => /^(create|open)(Orca|Meteora)/.test(call))).toEqual([]);
    expect(readFileSync(path.join(folder, 'sets.json'), 'utf8')).toBe(before);
  });

  it('makes only the missing position of an existing pool, and never changes the pool (PD-38)', async () => {
    const orcaWithoutPosition: PoolRecord = { ...(poolRecord(3) as PoolRecord), accounts: [] };
    const set = { ...completeSet(1), pools: [orcaWithoutPosition, poolRecord(5) as PoolRecord] };
    const { folder, chain } = await folderWith(set, (fake, owner) => {
      putSetOnChain(fake, set, owner);
    });

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(chain.calls.some((call) => call.startsWith('createOrcaPool'))).toBe(false);
    expect(chain.calls.some((call) => call.startsWith('openOrcaPosition'))).toBe(true);
    expect(chain.calls.some((call) => call.startsWith('createMeteoraPool'))).toBe(false);

    const saved = savedSet(folder);
    expect(poolOf(saved, 3)?.address).toBe(ADDRESS.pool3);
    expect(poolOf(saved, 3)?.accounts).toEqual([
      {
        name: 'position',
        address: ADDRESS.position2,
        program: 'whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc',
      },
    ]);
  });

  it('changes no existing pool or position (PD-38)', async () => {
    const set = completeSet(1);
    const { folder, chain } = await folderWith(set, (fake, owner) => {
      putSetOnChain(fake, set, owner);
    });
    const before = readFileSync(path.join(folder, 'sets.json'), 'utf8');
    const callsBefore = chain.calls.length;

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(0);
    expect(run.out).toContain('Set 1 is complete.');
    expect(chain.calls.slice(callsBefore).filter((call) => /^(create|open)(Orca|Meteora)/.test(call))).toEqual([]);
    expect(readFileSync(path.join(folder, 'sets.json'), 'utf8')).toBe(before);
  });

  it('stops for too little SOL on a pool transaction and keeps the pools already made (AC 9)', async () => {
    const set = { ...completeSet(1), pools: [] };
    const { folder, chain } = await folderWith(set, (fake, owner) => {
      putSetOnChain(fake, set, owner);
    });
    chain.failCall = {
      method: 'createMeteoraPool',
      at: 1,
      error: preflightRefusal(CUSTOM_ERROR_0X1, [
        `Program ${SYSTEM_PROGRAM} invoke [1]`,
        'Program log: Transfer: insufficient lamports 100, need 200000',
        `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
      ]),
    };

    const stopped = await runTool(folderEnv(folder), [], chain);

    expect(stopped.code).toBe(1);
    expect(stopped.err).toContain('has 10.000000000 SOL');
    expect(stopped.err).toContain('What is missing needs');
    expect(stopped.err).toContain('https://faucet.solana.com');
    expect(stopped.err).toContain('kept');

    // Pool 3 and its position are saved; pool 5 is still missing.
    const saved = savedSet(folder);
    expect(saved.pools.map((pool) => pool.number)).toEqual([3]);

    // A later run makes only the rest.
    chain.failCall = null;
    const next = await runTool(folderEnv(folder), [], chain);

    expect(next.code).toBe(0);
    expect(savedSet(folder).pools.map((pool) => pool.number)).toEqual([3, 5]);
  });
});