import { existsSync, readFileSync, unlinkSync, utimesSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it, vi } from 'vitest';

import { LOCK_MAX_SKEW_MS, LockHeldError, LockLostError, acquireLock } from '../src/lock.js';
import { readResultFile } from '../src/result-file.js';
import { encodeBase58 } from '../src/base58.js';
import {
  FakeChain,
  FIXED_NOW,
  folderEnv,
  removeFolder,
  runTool,
  tempFolder,
} from './harness.js';

const LAMPORTS_PER_SOL = 1_000_000_000n;

const folders: string[] = [];

function newFolder(): string {
  const folder = tempFolder();
  folders.push(folder);
  return folder;
}

afterEach(() => {
  vi.useRealTimers();
  for (const folder of folders.splice(0)) {
    removeFolder(folder);
  }
});

/** A UTC time as the tool writes it. */
function iso(milliseconds: number): string {
  return new Date(milliseconds).toISOString();
}

function lockPathOf(folder: string): string {
  return path.join(folder, 'run.lock');
}

/** Writes a lock file of the older form of SOLANADEXA-92 (only `startedAt`). */
function writeStartedAtLock(folder: string, startedAt: number): string {
  const lockPath = lockPathOf(folder);
  writeFileSync(lockPath, `${JSON.stringify({ startedAt: iso(startedAt) })}\n`, { mode: 0o600 });
  return lockPath;
}

/** Writes a lock file of this tool's form, with the fields that are given. */
function writeLock(folder: string, fields: { runId?: string; startedAt?: string; lockTime?: string }): string {
  const lockPath = lockPathOf(folder);
  writeFileSync(lockPath, `${JSON.stringify(fields)}\n`, { mode: 0o600 });
  return lockPath;
}

function readLock(folder: string): { runId?: string; startedAt?: string; lockTime?: string } {
  return JSON.parse(readFileSync(lockPathOf(folder), 'utf8')) as {
    runId?: string;
    startedAt?: string;
    lockTime?: string;
  };
}

/** A folder with a key, made by one quick run of the tool. */
async function folderWithKey(): Promise<string> {
  const folder = newFolder();
  const run = await runTool(folderEnv(folder), [], new FakeChain(), () => Date.now());
  expect(run.code).toBe(0);
  return folder;
}

function keyAddress(folder: string): string {
  const bytes = JSON.parse(readFileSync(path.join(folder, 'devnet-key.json'), 'utf8')) as number[];
  return encodeBase58(Uint8Array.from(bytes.slice(32)));
}

describe('the lock file (13.7.2)', () => {
  it('holds the run ID, the start time, and the lock time', () => {
    const folder = newFolder();
    const lock = acquireLock(folder, () => FIXED_NOW);

    expect(readLock(folder)).toEqual({
      runId: lock.runId,
      startedAt: iso(FIXED_NOW),
      lockTime: iso(FIXED_NOW),
    });
    lock.release();
    expect(existsSync(lock.path)).toBe(false);
  });

  it('holds a lock time exactly 5 minutes before or after now, and takes over one more millisecond', () => {
    const cases = [
      { offset: -LOCK_MAX_SKEW_MS, held: true },
      { offset: -LOCK_MAX_SKEW_MS - 1, held: false },
      { offset: LOCK_MAX_SKEW_MS, held: true },
      { offset: LOCK_MAX_SKEW_MS + 1, held: false },
    ];

    for (const { offset, held } of cases) {
      const folder = newFolder();
      writeLock(folder, { runId: 'other-run', startedAt: iso(FIXED_NOW), lockTime: iso(FIXED_NOW + offset) });

      if (held) {
        expect(() => acquireLock(folder, () => FIXED_NOW)).toThrow(LockHeldError);
      } else {
        const lock = acquireLock(folder, () => FIXED_NOW);
        expect(lock.runId).not.toBe('other-run');
        lock.release();
      }
    }
  });

  it('takes over a lock time in the year 2099', () => {
    const folder = newFolder();
    writeLock(folder, {
      runId: 'other-run',
      startedAt: iso(FIXED_NOW),
      lockTime: new Date('2099-01-01T00:00:00.000Z').toISOString(),
    });

    const lock = acquireLock(folder, () => FIXED_NOW);
    expect(lock.runId).not.toBe('other-run');
    lock.release();
  });

  it('uses startedAt of the older form of SOLANADEXA-92 as the lock time', () => {
    const folder = newFolder();
    writeStartedAtLock(folder, FIXED_NOW - LOCK_MAX_SKEW_MS);
    expect(() => acquireLock(folder, () => FIXED_NOW)).toThrow(LockHeldError);

    const older = newFolder();
    writeStartedAtLock(older, FIXED_NOW - LOCK_MAX_SKEW_MS - 1);
    const lock = acquireLock(older, () => FIXED_NOW);
    lock.release();
  });

  it('uses the file time of a lock with no readable time', () => {
    const folder = newFolder();
    const lockPath = lockPathOf(folder);
    writeFileSync(lockPath, 'not json\n', { mode: 0o600 });

    utimesSync(lockPath, new Date(FIXED_NOW - LOCK_MAX_SKEW_MS), new Date(FIXED_NOW - LOCK_MAX_SKEW_MS));
    expect(() => acquireLock(folder, () => FIXED_NOW)).toThrow(LockHeldError);

    utimesSync(lockPath, new Date(FIXED_NOW - LOCK_MAX_SKEW_MS - 1), new Date(FIXED_NOW - LOCK_MAX_SKEW_MS - 1));
    const lock = acquireLock(folder, () => FIXED_NOW);
    lock.release();
  });

  it('renews the lock every 30 seconds, so a long run keeps it', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();
    const lock = acquireLock(folder, () => Date.now());

    await vi.advanceTimersByTimeAsync(6 * 60 * 1000);

    expect(readLock(folder).lockTime).toBe(iso(FIXED_NOW + 6 * 60 * 1000));
    // A run that starts 6 minutes after the first run's start finds the renewed lock.
    expect(() => acquireLock(folder, () => Date.now())).toThrow(LockHeldError);
    lock.release();
  });

  it('stops the renewal at the end of the run', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();
    const lock = acquireLock(folder, () => Date.now());
    lock.release();

    // Another run's lock takes the file's place after this run ended.
    writeLock(folder, { runId: 'after-end', startedAt: iso(FIXED_NOW), lockTime: iso(FIXED_NOW) });
    const before = readFileSync(lockPathOf(folder), 'utf8');

    await vi.advanceTimersByTimeAsync(10 * 60 * 1000);

    expect(readFileSync(lockPathOf(folder), 'utf8')).toBe(before);
  });

  it('reports a lost lock when a renewal cannot write the file', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();
    const lock = acquireLock(folder, () => Date.now(), {
      writeLock: () => {
        throw new Error('the disk is full');
      },
    });

    await vi.advanceTimersByTimeAsync(30 * 1000);

    expect(() => lock.check()).toThrow(LockLostError);
    lock.release();
  });
});

describe('losing the lock (13.7.2)', () => {
  it("frees only the run's own lock, and leaves another run's lock byte for byte (R1-1)", () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();

    const runA = acquireLock(folder, () => Date.now());
    // Run B starts more than 5 minutes later, so it takes the lock over.
    vi.setSystemTime(FIXED_NOW + LOCK_MAX_SKEW_MS + 60 * 1000);
    const runB = acquireLock(folder, () => Date.now());
    const bText = readFileSync(lockPathOf(folder), 'utf8');

    runA.release();

    expect(readFileSync(lockPathOf(folder), 'utf8')).toBe(bText);
    expect(() => runA.check()).toThrow(LockLostError);
    // A third run started then stops at the held lock.
    expect(() => acquireLock(folder, () => Date.now())).toThrow(LockHeldError);
    runB.release();
  });

  it('reports a lost lock after another run took it over', () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();
    const runA = acquireLock(folder, () => Date.now());

    vi.setSystemTime(FIXED_NOW + LOCK_MAX_SKEW_MS + 60 * 1000);
    const runB = acquireLock(folder, () => Date.now());

    expect(() => runA.check()).toThrow(/lost its lock/);
    runA.release();
    runB.release();
  });

  it('reports a lost lock when the lock file is deleted, and frees nothing', () => {
    const folder = newFolder();
    const lock = acquireLock(folder, () => FIXED_NOW);

    unlinkSync(lock.path);

    expect(() => lock.check()).toThrow(LockLostError);
    expect(() => lock.release()).not.toThrow();
    expect(existsSync(lock.path)).toBe(false);
  });
});

describe('a run and its lock (13.7.2)', () => {
  it('stops a second run while the lock is held, and names the lock file and the 5-minute rule', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    const lockPath = writeLock(folder, {
      runId: 'other-run',
      startedAt: iso(FIXED_NOW - 60_000),
      lockTime: iso(FIXED_NOW - 60_000),
    });
    const second = await runTool(folderEnv(folder), [], chain);

    expect(second.code).toBe(1);
    expect(second.err).toContain(lockPath);
    expect(second.err).toContain('5 minutes');
    // The lock is taken before any chain call.
    expect(chain.calls).toEqual([]);
    // The lock of the other run stays as it is.
    expect(existsSync(lockPath)).toBe(true);
  });

  it('takes over a lock renewed more than 5 minutes before now', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    writeLock(folder, {
      runId: 'other-run',
      startedAt: iso(FIXED_NOW - 31 * 60 * 1000),
      lockTime: iso(FIXED_NOW - LOCK_MAX_SKEW_MS - 1),
    });
    const run = await runTool(folderEnv(folder), [], chain);

    // The run went past the lock: it read the balance of the key.
    expect(run.err).not.toContain('Another setup run');
    expect(chain.calls).toHaveLength(1);
    expect(chain.calls[0]).toMatch(/^getBalance /);
    // ... and its own lock is freed at the end.
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
  });

  it('keeps a lock renewed exactly 5 minutes before now', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    writeLock(folder, {
      runId: 'other-run',
      startedAt: iso(FIXED_NOW - 60 * 60 * 1000),
      lockTime: iso(FIXED_NOW - LOCK_MAX_SKEW_MS),
    });
    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Another setup run');
    expect(chain.calls).toEqual([]);
  });

  it('takes over a lock time in 2099', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    writeLock(folder, {
      runId: 'other-run',
      startedAt: iso(FIXED_NOW),
      lockTime: '2099-01-01T00:00:00.000Z',
    });
    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.err).not.toContain('Another setup run');
    expect(chain.calls).toHaveLength(1);
  });

  it('uses the file time of a lock with no readable time', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    const lockPath = path.join(folder, 'run.lock');
    writeFileSync(lockPath, 'not json\n', { mode: 0o600 });

    // A lock one minute old is held.
    utimesSync(lockPath, new Date(FIXED_NOW - 60_000), new Date(FIXED_NOW - 60_000));
    const young = await runTool(folderEnv(folder), [], chain);
    expect(young.code).toBe(1);
    expect(young.err).toContain('Another setup run');
    expect(chain.calls).toEqual([]);

    // A lock 6 minutes old is taken over.
    utimesSync(lockPath, new Date(FIXED_NOW - 6 * 60 * 1000), new Date(FIXED_NOW - 6 * 60 * 1000));
    const old = await runTool(folderEnv(folder), [], chain);
    expect(old.err).not.toContain('Another setup run');
    expect(chain.calls).toHaveLength(1);
    expect(existsSync(lockPath)).toBe(false);
  });

  it('keeps the lock of a working run, so a second run more than 5 minutes later is held', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = await folderWithKey();
    const address = keyAddress(folder);

    let releaseBalance: () => void = () => {};
    const balanceGate = new Promise<void>((resolve) => {
      releaseBalance = resolve;
    });
    const chain = new FakeChain();
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
    chain.getBalance = async () => {
      await balanceGate;
      return 10n * LAMPORTS_PER_SOL;
    };

    const firstRun = runTool(folderEnv(folder), [], chain, () => Date.now());
    // Six minutes pass while the first run works: its renewal keeps the lock.
    await vi.advanceTimersByTimeAsync(6 * 60 * 1000);

    const secondChain = new FakeChain();
    const second = await runTool(folderEnv(folder), [], secondChain, () => Date.now());

    expect(second.code).toBe(1);
    expect(second.err).toContain('Another setup run');
    expect(second.err).toContain(iso(FIXED_NOW + 6 * 60 * 1000));
    expect(secondChain.calls).toEqual([]);

    releaseBalance();
    expect((await firstRun).code).toBe(0);
  });

  it('stops before its next transaction when another run takes the lock over', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const resultPath = path.join(folder, 'sets.json');
    const lockPath = lockPathOf(folder);
    const foreign = `${JSON.stringify({
      runId: 'other-run',
      startedAt: iso(FIXED_NOW),
      lockTime: iso(FIXED_NOW),
    })}\n`;

    const chain = new FakeChain();
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
    let setsAtTakeover = '';
    chain.getBalance = async () => {
      setsAtTakeover = readFileSync(resultPath, 'utf8');
      writeFileSync(lockPath, foreign, { mode: 0o600 });
      return 10n * LAMPORTS_PER_SOL;
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('lost its lock');
    // No transaction was sent after the takeover.
    expect(chain.calls.filter((call) => call.startsWith('create'))).toEqual([]);
    expect(chain.calls.filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    // The result file was not written after the takeover.
    expect(readFileSync(resultPath, 'utf8')).toBe(setsAtTakeover);
    // The lock of the other run is unchanged.
    expect(readFileSync(lockPath, 'utf8')).toBe(foreign);
  });

  it('stops before its next save when the lock is taken over during a transaction', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const resultPath = path.join(folder, 'sets.json');
    const lockPath = lockPathOf(folder);
    const foreign = `${JSON.stringify({
      runId: 'other-run',
      startedAt: iso(FIXED_NOW),
      lockTime: iso(FIXED_NOW),
    })}\n`;

    const chain = new FakeChain();
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
    let setsAtTakeover = '';
    const originalCreateMint = chain.createMint.bind(chain);
    chain.createMint = async (decimals: number, authority: string) => {
      // The first transaction starts, then another run takes the lock over.
      setsAtTakeover = readFileSync(resultPath, 'utf8');
      writeFileSync(lockPath, foreign, { mode: 0o600 });
      return originalCreateMint(decimals, authority);
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('lost its lock');
    // Exactly the one transaction that was already running was sent.
    expect(chain.calls.filter((call) => call.startsWith('createMint '))).toHaveLength(1);
    expect(chain.calls.filter((call) => call.startsWith('mintSupply'))).toEqual([]);
    // The record of that token was not saved.
    expect(readFileSync(resultPath, 'utf8')).toBe(setsAtTakeover);
    expect(readResultFile(resultPath).sets[0]?.tokens).toEqual([]);
    expect(readFileSync(lockPath, 'utf8')).toBe(foreign);
  });

  it('stops when the lock file is deleted while the run works', async () => {
    const folder = await folderWithKey();
    const address = keyAddress(folder);
    const lockPath = lockPathOf(folder);

    const chain = new FakeChain();
    chain.balances.set(address, 10n * LAMPORTS_PER_SOL);
    chain.getBalance = async () => {
      unlinkSync(lockPath);
      return 10n * LAMPORTS_PER_SOL;
    };

    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('lost its lock');
    expect(chain.calls.filter((call) => call.startsWith('create'))).toEqual([]);
    expect(existsSync(lockPath)).toBe(false);
  });

  it('stops writing the lock folder when the run ends', async () => {
    vi.useFakeTimers();
    vi.setSystemTime(FIXED_NOW);
    const folder = newFolder();

    expect((await runTool(folderEnv(folder), [], new FakeChain(), () => Date.now())).code).toBe(0);

    // The run ended. Another file takes the lock's place, and the timers move on.
    writeLock(folder, { runId: 'after-end', startedAt: iso(FIXED_NOW), lockTime: iso(FIXED_NOW) });
    const before = readFileSync(lockPathOf(folder), 'utf8');
    await vi.advanceTimersByTimeAsync(10 * 60 * 1000);

    expect(readFileSync(lockPathOf(folder), 'utf8')).toBe(before);
  });

  it('frees the lock at the end of every run, with exit code 0 and with exit code 1', async () => {
    const folder = newFolder();
    // First run: exit 0 after the key.
    expect((await runTool(folderEnv(folder), [], new FakeChain())).code).toBe(0);
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
    // Second run: exit 1 at the balance check.
    expect((await runTool(folderEnv(folder), [], new FakeChain())).code).toBe(1);
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
  });
});
