/**
 * One run at a time (architecture.md 13.7.2).
 *
 * The run makes `run.lock` in the key folder. The file holds the run ID, the
 * start time, and the lock time, which is the time of the last renewal.
 *
 * While a run works it renews its lock every 30 seconds, so a slow run keeps
 * it, however long it works. A lock is held while its lock time is at most 5
 * minutes before or after the current time. Any other lock is taken over: the
 * lock of a run that was killed or crashed, a lock written before a clock
 * change, or a file made by hand.
 *
 * The run checks its lock before each save and each transaction. A run never
 * deletes or changes the lock of another run.
 */

import { randomUUID } from 'node:crypto';
import { closeSync, openSync, readFileSync, statSync, unlinkSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { Stop } from './errors.js';
import { lockLostMessage } from './messages.js';
import { LOCK_FILE } from './paths.js';

/** A lock whose time is more than this before or after now is taken over (13.7.2). */
export const LOCK_MAX_SKEW_MS = 5 * 60 * 1000;

/** The run writes its lock time again after this wait (13.7.2). */
export const LOCK_RENEW_MS = 30 * 1000;

/** What is in the lock file. */
interface LockFileContent {
  readonly runId: string;
  readonly startedAt: string;
  readonly lockTime: string;
}

/** The lock of one run. */
export interface Lock {
  /** The path of the lock file. */
  readonly path: string;
  /** The random ID of this run, written in its lock file. */
  readonly runId: string;
  /**
   * Checks that the lock file still holds this run's ID.
   *
   * @throws {LockLostError} another run took the lock over, the file is gone,
   * or a renewal could not write the file.
   */
  check(): void;
  /** Stops the renewal and deletes the lock file, but only when it is this run's own. */
  release(): void;
}

/** The lock is held by another run: this run must stop before its start. */
export class LockHeldError extends Error {
  readonly lockPath: string;
  /** The lock time of the other run, in milliseconds, or null when it cannot be read. */
  readonly lockTime: number | null;

  constructor(lockPath: string, lockTime: number | null) {
    super(`The setup tool is already running (lock file ${lockPath}).`);
    this.name = 'LockHeldError';
    this.lockPath = lockPath;
    this.lockTime = lockTime;
  }
}

/** The run lost its lock while it worked (13.7.2, 13.7.6). */
export class LockLostError extends Stop {
  constructor(lockPath: string) {
    super(lockLostMessage(lockPath));
    this.name = 'LockLostError';
  }
}

/** What a test may replace, so it never waits in real time. */
export interface LockDeps {
  readonly setInterval?: (callback: () => void, milliseconds: number) => ReturnType<typeof setInterval>;
  readonly clearInterval?: (timer: ReturnType<typeof setInterval>) => void;
  /** Writes the lock file; a test may make it fail. */
  readonly writeLock?: (lockPath: string, text: string) => void;
}

/**
 * Takes the lock of the folder.
 *
 * @param folder the key folder.
 * @param now the current time in milliseconds since the epoch; the run renews
 *   the lock with it, so a test can move time.
 * @returns the lock of this run.
 * @throws {LockHeldError} another run holds the lock.
 */
export function acquireLock(folder: string, now: () => number, deps: LockDeps = {}): Lock {
  const lockPath = path.join(folder, LOCK_FILE);
  const runId = randomUUID();
  const startedAt = now();
  const writeLock = deps.writeLock ?? ((filePath: string, text: string) => writeFileSync(filePath, text, { mode: 0o600 }));
  const content = lockText(runId, startedAt, startedAt);

  try {
    writeNewLock(lockPath, content);
  } catch (error) {
    if (!isAlreadyExists(error)) {
      throw error;
    }
    const lockTime = readLockTime(lockPath);
    if (isHeld(lockTime, now())) {
      throw new LockHeldError(lockPath, lockTime);
    }
    // The other run is gone, or its clock is wrong: take the lock over.
    writeLock(lockPath, content);
  }

  let lost = false;
  let released = false;

  const timer = (deps.setInterval ?? setInterval)(() => {
    if (released || lost) {
      return;
    }
    try {
      const current = readLockContent(lockPath);
      if (current === null || current.runId !== runId) {
        // Another run took the lock over, or the file is gone (13.7.2).
        lost = true;
        return;
      }
      writeLock(lockPath, lockText(runId, startedAt, now()));
    } catch {
      // A renewal that could not write the file stops the run at its next check.
      lost = true;
    }
  }, LOCK_RENEW_MS);

  // The renewal must never keep the Node.js process alive (13.7.2).
  unref(timer);

  return {
    path: lockPath,
    runId,
    check(): void {
      if (lost) {
        throw new LockLostError(lockPath);
      }
      const current = readLockContent(lockPath);
      if (current === null || current.runId !== runId) {
        throw new LockLostError(lockPath);
      }
    },
    release(): void {
      if (released) {
        return;
      }
      released = true;
      (deps.clearInterval ?? clearInterval)(timer);
      // Delete the file only when it still holds this run's ID. The lock of
      // another run, or a file that is gone, stays as it is, with no error.
      const current = readLockContent(lockPath);
      if (current === null || current.runId !== runId) {
        return;
      }
      try {
        unlinkSync(lockPath);
      } catch (error) {
        if (!isNotFound(error)) {
          throw error;
        }
      }
    },
  };
}

/** The text of a lock file. */
function lockText(runId: string, startedAt: number, lockTime: number): string {
  const content: LockFileContent = {
    runId,
    startedAt: new Date(startedAt).toISOString(),
    lockTime: new Date(lockTime).toISOString(),
  };
  return `${JSON.stringify(content)}\n`;
}

/** True when a lock with this lock time is held at `now` (13.7.2). */
function isHeld(lockTime: number | null, now: number): boolean {
  return lockTime !== null && Math.abs(now - lockTime) <= LOCK_MAX_SKEW_MS;
}

/** Makes the lock file; fails when it is already there. */
function writeNewLock(lockPath: string, content: string): void {
  const fd = openSync(lockPath, 'wx', 0o600);
  try {
    writeFileSync(fd, content);
  } finally {
    closeSync(fd);
  }
}

/**
 * The content of the lock file when it has the fields of this tool, else null.
 * A lock of the older form of SOLANADEXA-92 (only `startedAt`) is not this
 * run's own, so its run ID never matches.
 */
function readLockContent(lockPath: string): LockFileContent | null {
  let text: string;
  try {
    text = readFileSync(lockPath, 'utf8');
  } catch {
    return null;
  }
  try {
    const value: unknown = JSON.parse(text);
    if (typeof value === 'object' && value !== null) {
      const candidate = value as Record<string, unknown>;
      const runId = candidate['runId'];
      const startedAt = candidate['startedAt'];
      const lockTime = candidate['lockTime'];
      if (typeof runId === 'string' && typeof startedAt === 'string' && typeof lockTime === 'string') {
        return { runId, startedAt, lockTime };
      }
    }
  } catch {
    // A lock that is not JSON has no run ID and no readable time.
  }
  return null;
}

/**
 * The lock time in milliseconds: `lockTime`, else the start time of the older
 * form of SOLANADEXA-92. A lock with no readable time uses the time of the
 * file's last change (13.7.2).
 */
function readLockTime(lockPath: string): number | null {
  let text: string | null = null;
  try {
    text = readFileSync(lockPath, 'utf8');
  } catch {
    // Fall through to the file time.
  }
  if (text !== null) {
    try {
      const value: unknown = JSON.parse(text);
      if (typeof value === 'object' && value !== null) {
        const fields = value as Record<string, unknown>;
        for (const field of ['lockTime', 'startedAt']) {
          const raw = fields[field];
          if (typeof raw === 'string') {
            const time = Date.parse(raw);
            if (!Number.isNaN(time)) {
              return time;
            }
          }
        }
      }
    } catch {
      // A lock without a readable time uses its file time below.
    }
  }
  try {
    return statSync(lockPath).mtimeMs;
  } catch {
    return null;
  }
}

/** Never keep the process alive for the renewal timer. */
function unref(timer: ReturnType<typeof setInterval>): void {
  const handle = timer as unknown as { unref?: () => void };
  if (typeof handle.unref === 'function') {
    handle.unref();
  }
}

function isAlreadyExists(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'EEXIST';
}

function isNotFound(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'ENOENT';
}
