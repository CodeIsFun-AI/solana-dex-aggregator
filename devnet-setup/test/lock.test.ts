import { existsSync, utimesSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { afterEach, describe, expect, it } from 'vitest';

import { removeFolder, FakeChain, FIXED_NOW, folderEnv, runTool, tempFolder } from './harness.js';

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

function writeLock(folder: string, startedAt: number): string {
  const lockPath = path.join(folder, 'run.lock');
  writeFileSync(lockPath, `${JSON.stringify({ startedAt: new Date(startedAt).toISOString() })}\n`, { mode: 0o600 });
  return lockPath;
}

describe('one run at a time (13.7.2)', () => {
  it('stops a second run while the lock is held, and names the lock file', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    const lockPath = writeLock(folder, FIXED_NOW - 60_000);
    const second = await runTool(folderEnv(folder), [], chain);

    expect(second.code).toBe(1);
    expect(second.err).toContain(lockPath);
    // The lock is taken before any chain call.
    expect(chain.calls).toEqual([]);
    // The lock of the other run stays as it is.
    expect(existsSync(lockPath)).toBe(true);
  });

  it('takes over a lock older than 30 minutes', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    writeLock(folder, FIXED_NOW - 31 * 60 * 1000);
    const run = await runTool(folderEnv(folder), [], chain);

    // The run went past the lock: it read the balance of the key.
    expect(run.err).not.toContain('Another setup run');
    expect(chain.calls).toHaveLength(1);
    expect(chain.calls[0]).toMatch(/^getBalance /);
    // ... and its own lock is freed at the end.
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
  });

  it('keeps a lock of exactly 30 minutes', async () => {
    const folder = newFolder();
    const chain = new FakeChain();
    await runTool(folderEnv(folder), [], chain);

    writeLock(folder, FIXED_NOW - 30 * 60 * 1000);
    const run = await runTool(folderEnv(folder), [], chain);

    expect(run.code).toBe(1);
    expect(run.err).toContain('Another setup run');
    expect(chain.calls).toEqual([]);
  });

  it('frees the lock at the end of every run', async () => {
    const folder = newFolder();
    // First run: exit 0 after the key.
    expect((await runTool(folderEnv(folder), [], new FakeChain())).code).toBe(0);
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
    // Second run: exit 1 at the balance check.
    expect((await runTool(folderEnv(folder), [], new FakeChain())).code).toBe(1);
    expect(existsSync(path.join(folder, 'run.lock'))).toBe(false);
  });

  it('uses the file time of a lock with no readable start time', async () => {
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

    // A lock 31 minutes old is taken over.
    utimesSync(lockPath, new Date(FIXED_NOW - 31 * 60 * 1000), new Date(FIXED_NOW - 31 * 60 * 1000));
    const old = await runTool(folderEnv(folder), [], chain);
    expect(old.err).not.toContain('Another setup run');
    expect(chain.calls).toHaveLength(1);
    expect(existsSync(lockPath)).toBe(false);
  });
});