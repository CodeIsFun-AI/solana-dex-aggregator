import { existsSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { Stop } from '../src/errors.js';
import { isAddress } from '../src/base58.js';
import {
  chooseSet,
  costOf,
  emptyResultFile,
  listMissing,
  newSet,
  readResultFile,
  savedAccounts,
  useSaveCheck,
  writeResultFile,
  type ResultFileWriter,
} from '../src/result-file.js';
import {
  ADDRESS,
  FIXED_NOW,
  completeSet,
  removeFolder,
  resultFileOf,
  tempFolder,
  tokenRecord,
} from './harness.js';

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

describe('the result file (13.7.5)', () => {
  it('is empty when the file is not there yet', () => {
    const folder = newFolder();
    expect(readResultFile(path.join(folder, 'sets.json'))).toEqual(emptyResultFile());
  });

  it('reads back what it wrote, and leaves no new file behind', () => {
    const folder = newFolder();
    const filePath = path.join(folder, 'sets.json');
    const result = resultFileOf([completeSet(1)]);

    writeResultFile(filePath, result);

    expect(readResultFile(filePath)).toEqual(result);
    expect(existsSync(`${filePath}.tmp`)).toBe(false);
  });

  it('checks the lock of the run before it saves, and saves nothing when the lock is lost (13.7.2)', () => {
    const folder = newFolder();
    const filePath = path.join(folder, 'sets.json');
    const saved = resultFileOf([completeSet(1)]);
    writeResultFile(filePath, saved);
    const savedText = readFileSync(filePath, 'utf8');

    const lost = (): void => {
      throw new Stop('This setup run lost its lock.');
    };
    useSaveCheck(filePath, lost);
    try {
      expect(() => writeResultFile(filePath, resultFileOf([completeSet(1), completeSet(2)]))).toThrow(/lost its lock/);
      expect(readFileSync(filePath, 'utf8')).toBe(savedText);
    } finally {
      useSaveCheck(filePath, null);
    }
  });

  it('never leaves a broken result file when a write crashes', () => {
    const folder = newFolder();
    const filePath = path.join(folder, 'sets.json');
    const saved = resultFileOf([completeSet(1)]);
    writeResultFile(filePath, saved);
    const savedText = readFileSync(filePath, 'utf8');

    // A writer that stops in the middle of the new file, before the rename.
    const crashing: ResultFileWriter = {
      writeFile: (target, text) => {
        writeFileSync(target, text.slice(0, 20));
        throw new Error('the disk is full');
      },
      rename: renameSync,
      remove: (target) => {
        rmSync(target, { force: true });
      },
    };

    expect(() => writeResultFile(filePath, resultFileOf([completeSet(1), completeSet(2)]), crashing)).toThrow(
      /disk is full/,
    );
    // The old result file is as it was, and the half-written file is gone.
    expect(readFileSync(filePath, 'utf8')).toBe(savedText);
    expect(existsSync(`${filePath}.tmp`)).toBe(false);
  });

  it('refuses a file that is not a result file', () => {
    const folder = newFolder();
    const filePath = path.join(folder, 'sets.json');
    writeFileSync(filePath, '{"version":2,"sets":[]}\n');

    expect(() => readResultFile(filePath)).toThrow(Stop);
    expect(() => readResultFile(filePath)).toThrow(/Result file not valid/);
  });

  it('refuses broken JSON', () => {
    const folder = newFolder();
    const filePath = path.join(folder, 'sets.json');
    writeFileSync(filePath, '{"version":1,"sets":[\n');

    expect(() => readResultFile(filePath)).toThrow(/Result file not valid/);
    expect(() => readResultFile(filePath)).toThrow(/is not JSON/);
  });
});

describe('choosing the set (13.7.1, 13.7.5)', () => {
  it('makes set 1 when the file is empty', () => {
    const result = emptyResultFile();
    const chosen = chooseSet(result, { set: null, newSet: false }, FIXED_NOW);

    expect(chosen.created).toBe(true);
    expect(chosen.set.number).toBe(1);
    expect(chosen.set.madeAt).toBe(new Date(FIXED_NOW).toISOString());
    expect(result.sets).toHaveLength(1);
  });

  it('works on set 1 without making it again', () => {
    const result = resultFileOf([completeSet(1)]);
    const chosen = chooseSet(result, { set: null, newSet: false }, FIXED_NOW);

    expect(chosen.created).toBe(false);
    expect(result.sets).toHaveLength(1);
  });

  it('makes the next set with --new-set, and never changes an older set', () => {
    const first = completeSet(1);
    const result = resultFileOf([first]);
    const chosen = chooseSet(result, { set: null, newSet: true }, FIXED_NOW);

    expect(chosen.created).toBe(true);
    expect(chosen.set.number).toBe(2);
    expect(chosen.set.tokens).toEqual([]);
    expect(result.sets[0]).toEqual(first);
  });

  it('works on the set of --set', () => {
    const result = resultFileOf([completeSet(1), completeSet(2)]);
    expect(chooseSet(result, { set: 2, newSet: false }, FIXED_NOW).set.number).toBe(2);
  });

  it('names --set when the set does not exist', () => {
    const result = resultFileOf([completeSet(1)]);
    expect(() => chooseSet(result, { set: 3, newSet: false }, FIXED_NOW)).toThrow(/--set 3/);
    expect(() => chooseSet(emptyResultFile(), { set: 1, newSet: false }, FIXED_NOW)).toThrow(/no set yet/);
  });

  it('makes the next set below the largest set number as before', () => {
    const empty = emptyResultFile();
    expect(chooseSet(empty, { set: null, newSet: true }, FIXED_NOW).set.number).toBe(1);

    const several = resultFileOf([completeSet(1), completeSet(2)]);
    expect(chooseSet(several, { set: null, newSet: true }, FIXED_NOW).set.number).toBe(3);
  });

  it('makes the largest set number from one below it', () => {
    const result = resultFileOf([newSet(Number.MAX_SAFE_INTEGER - 1, FIXED_NOW)]);

    const chosen = chooseSet(result, { set: null, newSet: true }, FIXED_NOW);

    expect(chosen.created).toBe(true);
    expect(chosen.set.number).toBe(Number.MAX_SAFE_INTEGER);
    expect(result.sets).toHaveLength(2);
  });

  it('stops --new-set when the highest set number is the largest, and adds no set', () => {
    const largest = completeSet(Number.MAX_SAFE_INTEGER);
    const result = resultFileOf([largest]);

    expect(() => chooseSet(result, { set: null, newSet: true }, FIXED_NOW)).toThrow(/--new-set/);
    expect(() => chooseSet(result, { set: null, newSet: true }, FIXED_NOW)).toThrow(/9007199254740991/);
    expect(() => chooseSet(result, { set: null, newSet: true }, FIXED_NOW)).toThrow(/still works on an existing set/);
    // No set was added.
    expect(result.sets).toEqual([largest]);
  });
});

describe('what is missing and what it costs (13.7.6)', () => {
  it('lists the six tokens and the five pools of an empty set, for 1.72 SOL', () => {
    const empty = chooseSet(emptyResultFile(), { set: null, newSet: false }, FIXED_NOW).set;
    const parts = listMissing(empty, null);

    expect(parts).toHaveLength(11);
    expect(parts.filter((part) => part.kind === 'token')).toHaveLength(6);
    expect(parts.filter((part) => part.kind === 'pool')).toHaveLength(5);
    expect(costOf(parts)).toBe(1_720_000_000n);
    expect(parts[0]?.label).toContain('TST1');
    expect(parts[6]?.label).toContain('Raydium AMM v4');
  });

  it('adds the stock of the given wallet, for 0.02 SOL', () => {
    const empty = chooseSet(emptyResultFile(), { set: null, newSet: false }, FIXED_NOW).set;
    const parts = listMissing(empty, ADDRESS.token1);

    expect(parts.filter((part) => part.kind === 'stock')).toHaveLength(1);
    expect(costOf(parts)).toBe(1_740_000_000n);
  });

  it('lists nothing when the whole set is made', () => {
    expect(listMissing(completeSet(1), null)).toEqual([]);
  });

  it('counts a token without its metadata account as missing', () => {
    const set = completeSet(1);
    const tokens = set.tokens.map((token) =>
      token.symbol === 'TST2' ? { ...token, metadataAccount: null } : token,
    );
    const parts = listMissing({ ...set, tokens }, null);

    expect(parts).toHaveLength(1);
    expect(parts[0]?.label).toContain('TST2');
  });

  it('counts a pool without its position as missing', () => {
    const set = completeSet(1);
    const pools = set.pools.map((pool) => (pool.number === 4 ? { ...pool, accounts: [] } : pool));
    const parts = listMissing({ ...set, pools }, null);

    expect(parts).toHaveLength(1);
    expect(parts[0]?.label).toContain('Pool 4');
  });

  it('accepts the six token records of a whole set', () => {
    for (let index = 0; index < 6; index += 1) {
      const token = tokenRecord(index);
      expect(isAddress(token.mint)).toBe(true);
      expect(isAddress(token.metadataAccount as string)).toBe(true);
    }
  });
});

describe('saved accounts of a set (13.7.5)', () => {
  it('gives every saved account with the program that must own it', () => {
    const saved = savedAccounts(completeSet(1));
    const byName = new Map(saved.map((account) => [account.name, account]));

    expect(saved).toHaveLength(6 + 6 + 5 + 4);
    expect(byName.get('mint of TST1')?.program).toBe('TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
    expect(byName.get('metadata account of TST1')?.program).toBe('metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s');
    expect(byName.get('market of pool 1')?.program).toBe('EoTcMgcDRTJVZDMZWBoU6rhYHZfkNTVEAfz3uUJRcYGj');
    expect(byName.get('position of pool 3')?.program).toBe('whirLbMiicVdio4qvUfM5KAg6Ct8VwpYzGff3uctyCc');
    expect(byName.get('pool 1 account')?.program).toBe('DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav');
  });

  it('refuses a saved address that is not a Solana address', () => {
    const set = completeSet(1);
    const broken = {
      ...set,
      tokens: set.tokens.map((token, index) => (index === 0 ? { ...token, mint: 'nope' } : token)),
    };

    expect(() => savedAccounts(broken)).toThrow(Stop);
    expect(() => savedAccounts(broken)).toThrow(/Set 1 is broken/);
  });
});