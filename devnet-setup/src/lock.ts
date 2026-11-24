/**
 * One run at a time (architecture.md 13.7.2).
 *
 * The run makes `run.lock` in the key folder with its start time. A second run
 * stops while the lock is held. A lock older than 30 minutes is taken over,
 * because the run that made it is gone.
 */

import { closeSync, openSync, readFileSync, statSync, unlinkSync, writeFileSync } from 'node:fs';
import path from 'node:path';

import { LOCK_FILE } from './paths.js';

/** A lock older than this belongs to a run that is gone (13.7.2). */
export const LOCK_MAX_AGE_MS = 30 * 60 * 1000;

/** The lock is held by another run. */
export class LockHeldError extends Error {
  readonly lockPath: string;
  readonly startedAt: number | null;

  constructor(lockPath: string, startedAt: number | null) {
    super(`The setup tool is already running (lock file ${lockPath}).`);
    this.name = 'LockHeldError';
    this.lockPath = lockPath;
    this.startedAt = startedAt;
  }
}

/**
 * Takes the lock of the folder.
 *
 * @param now the start time of this run, in milliseconds since the epoch.
 * @returns a function that frees the lock.
 * @throws {LockHeldError} another run holds a lock younger than 30 minutes.
 */
export function acquireLock(folder: string, now: number): () => void {
  const lockPath = path.join(folder, LOCK_FILE);
  const content = `${JSON.stringify({ startedAt: new Date(now).toISOString() })}\n`;

  try {
    writeNewLock(lockPath, content);
  } catch (error) {
    if (!isAlreadyExists(error)) {
      throw error;
    }
    const startedAt = lockStart(lockPath);
    if (startedAt !== null && now - startedAt <= LOCK_MAX_AGE_MS) {
      throw new LockHeldError(lockPath, startedAt);
    }
    writeFileSync(lockPath, content, { mode: 0o600 });
  }

  let released = false;
  return () => {
    if (released) {
      return;
    }
    released = true;
    try {
      unlinkSync(lockPath);
    } catch (error) {
      if (!isNotFound(error)) {
        throw error;
      }
    }
  };
}

function writeNewLock(lockPath: string, content: string): void {
  const fd = openSync(lockPath, 'wx', 0o600);
  try {
    writeFileSync(fd, content);
  } finally {
    closeSync(fd);
  }
}

/**
 * The start time of the lock in milliseconds, or null when the lock cannot be
 * read and its file is gone.
 */
function lockStart(lockPath: string): number | null {
  let text: string | null = null;
  try {
    text = readFileSync(lockPath, 'utf8');
  } catch {
    return null;
  }
  if (text !== null) {
    try {
      const value: unknown = JSON.parse(text);
      if (typeof value === 'object' && value !== null && 'startedAt' in value) {
        const startedAt = (value as { startedAt?: unknown }).startedAt;
        if (typeof startedAt === 'string') {
          const time = Date.parse(startedAt);
          if (!Number.isNaN(time)) {
            return time;
          }
        }
      }
    } catch {
      // A lock without a readable start time uses its file time below.
    }
  }
  // A run that crashed may leave a lock with no start time. Its file time says
  // how old it is.
  try {
    return statSync(lockPath).mtimeMs;
  } catch {
    return null;
  }
}

function isAlreadyExists(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'EEXIST';
}

function isNotFound(error: unknown): boolean {
  return typeof error === 'object' && error !== null && (error as { code?: unknown }).code === 'ENOENT';
}