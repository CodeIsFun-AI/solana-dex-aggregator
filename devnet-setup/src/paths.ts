/**
 * The folder of the tool (architecture.md 13.7.2).
 *
 * The key and the result file live outside the repository, in
 * `~/.dexagg-devnet/` or in the folder of `DEXAGG_DEVNET_HOME`. A folder inside
 * the repository stops the run.
 */

import { chmodSync, mkdirSync, realpathSync } from 'node:fs';
import { homedir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

/** The key file of the setup tool (13.7.2). */
export const KEY_FILE = 'devnet-key.json';

/** The result file of the setup tool (13.7.5). */
export const RESULT_FILE = 'sets.json';

/** The lock file of the setup tool (13.7.2). */
export const LOCK_FILE = 'run.lock';

/** Only the person who runs the tool may read the folder. */
const FOLDER_MODE = 0o700;

/** The repository root: `devnet-setup/` sits in it. */
export function repositoryRoot(): string {
  // This file is `devnet-setup/src/paths.ts`.
  return path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
}

/**
 * The folder of the tool: `DEXAGG_DEVNET_HOME` when it is set, else
 * `~/.dexagg-devnet/` (13.7.2).
 */
export function homeFolder(env: Record<string, string | undefined>): string {
  const configured = env['DEXAGG_DEVNET_HOME'];
  const folder = configured !== undefined && configured !== '' ? configured : path.join(homedir(), '.dexagg-devnet');
  return path.resolve(folder);
}

/**
 * True when the folder is the repository or inside it. Such a folder would put
 * the key in git, so the run refuses it (13.7.2).
 */
export function isInsideRepository(folder: string, root: string = repositoryRoot()): boolean {
  const target = realPathLoose(folder);
  const repository = realPathLoose(root);
  return target === repository || target.startsWith(repository + path.sep);
}

/**
 * The real path of a file or folder, also when it does not exist yet: the
 * deepest existing parent is resolved, the rest is added as it is.
 */
function realPathLoose(target: string): string {
  const absolute = path.resolve(target);
  const missing: string[] = [];
  let current = absolute;
  for (;;) {
    try {
      const real = realpathSync(current);
      return missing.length === 0 ? real : path.join(real, ...missing.reverse());
    } catch {
      const parent = path.dirname(current);
      if (parent === current) {
        return absolute;
      }
      missing.push(path.basename(current));
      current = parent;
    }
  }
}

/** Makes the folder when it does not exist, and gives it mode 700 (13.7.2). */
export function ensureFolder(folder: string): void {
  mkdirSync(folder, { recursive: true, mode: FOLDER_MODE });
  // `mode` is used only for a new folder, so an existing folder is set as well.
  chmodSync(folder, FOLDER_MODE);
}