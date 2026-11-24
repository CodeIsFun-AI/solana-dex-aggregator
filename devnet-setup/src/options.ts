/**
 * The command line options of the setup tool (architecture.md 13.7.1).
 *
 * Every option and every value is checked before the run takes the lock or
 * calls the chain. A wrong option or value stops the run with a message that
 * names the option.
 */

import { isAddress } from './base58.js';
import { OptionError } from './errors.js';

/** The devnet HTTP address used when `--rpc` is not given (13.7.1). */
export const DEFAULT_RPC = 'https://api.devnet.solana.com';

/** What the person asked for. */
export interface Options {
  /** Send the stock to this wallet's public address (13.7.4). */
  readonly wallet: string | null;
  /** Work on this set number, when given. */
  readonly set: number | null;
  /** Make the next set and work on it. */
  readonly newSet: boolean;
  /** The devnet HTTP address. */
  readonly rpc: string;
}

/**
 * Reads the options of `npm run setup -- [options]`.
 *
 * @throws {OptionError} a wrong option or value, with a message that names it.
 */
export function parseOptions(argv: readonly string[]): Options {
  let wallet: string | null = null;
  let set: number | null = null;
  let newSet = false;
  let rpc = DEFAULT_RPC;
  const given = new Set<string>();

  for (let i = 0; i < argv.length; i += 1) {
    const name = argv[i] as string;
    if (!name.startsWith('--')) {
      throw new OptionError(`Unexpected argument "${name}". Run the tool with: npm run setup -- [options]`);
    }
    if (given.has(name)) {
      throw new OptionError(`Option "${name}" is given more than once.`);
    }
    given.add(name);

    switch (name) {
      case '--wallet': {
        const value = valueOf(argv, i, name);
        i += 1;
        if (!isAddress(value)) {
          throw new OptionError(
            `Option "--wallet" needs a devnet wallet address: base58 text of 32 bytes. Got "${value}".`,
          );
        }
        wallet = value;
        break;
      }
      case '--set': {
        const value = valueOf(argv, i, name);
        i += 1;
        if (!/^[1-9][0-9]*$/.test(value)) {
          throw new OptionError(`Option "--set" needs a set number of 1 or more. Got "${value}".`);
        }
        const number = Number(value);
        if (!Number.isSafeInteger(number)) {
          throw new OptionError(`Option "--set" needs a set number of 1 or more. Got "${value}".`);
        }
        set = number;
        break;
      }
      case '--new-set': {
        newSet = true;
        break;
      }
      case '--rpc': {
        const value = valueOf(argv, i, name);
        i += 1;
        rpc = checkRpc(value);
        break;
      }
      default:
        throw new OptionError(
          `Unknown option "${name}". The options are --wallet <address>, --set <n>, --new-set, and --rpc <url>.`,
        );
    }
  }

  if (set !== null && newSet) {
    throw new OptionError('Options "--set" and "--new-set" cannot be used together.');
  }

  return { wallet, set, newSet, rpc };
}

/** The value after an option; the next word of the command line. */
function valueOf(argv: readonly string[], index: number, name: string): string {
  const value = argv[index + 1];
  if (value === undefined || value.startsWith('--')) {
    throw new OptionError(`Option "${name}" needs a value.`);
  }
  return value;
}

/** An `--rpc` value: an http or https address. */
function checkRpc(value: string): string {
  let url: URL;
  try {
    url = new URL(value);
  } catch {
    throw new OptionError(`Option "--rpc" needs an http or https address. Got "${value}".`);
  }
  if (url.protocol !== 'http:' && url.protocol !== 'https:') {
    throw new OptionError(`Option "--rpc" needs an http or https address. Got "${value}".`);
  }
  return value;
}