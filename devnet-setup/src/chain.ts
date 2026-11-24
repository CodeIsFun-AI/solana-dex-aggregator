/**
 * The only place where the tool talks to the chain (architecture.md 13.7.3).
 *
 * HTTP to `--rpc` only, no WebSocket. An HTTP 429 or a network error is tried
 * again after 0.5, 1, 2, and 4 s; after that the call fails. Automated tests
 * replace this module with a fake chain (`technical-standards.md` 14).
 */

import { ChainError } from './errors.js';

/** The chain calls the run needs. */
export interface Chain {
  /** The balance of an address, in lamports. */
  getBalance(address: string): Promise<bigint>;

  /** The program that owns an account, or null when the account is not there. */
  getAccountOwner(address: string): Promise<string | null>;
}

/** The waits before the 2nd, 3rd, 4th, and 5th try (13.7.3). */
export const RETRY_DELAYS_MS = [500, 1000, 2000, 4000] as const;

/** One call may not hang forever. */
const REQUEST_TIMEOUT_MS = 20_000;

/** What the chain module may be given instead, for tests. */
export interface RpcChainDeps {
  readonly fetch?: typeof globalThis.fetch;
  readonly sleep?: (milliseconds: number) => Promise<void>;
  readonly timeoutMs?: number;
}

interface RpcAnswer {
  readonly result?: unknown;
  readonly error?: { readonly code?: unknown; readonly message?: unknown };
}

/**
 * The real chain: JSON-RPC over HTTP to the devnet address.
 */
export class RpcChain implements Chain {
  private readonly url: string;
  private readonly fetchImpl: typeof globalThis.fetch;
  private readonly sleep: (milliseconds: number) => Promise<void>;
  private readonly timeoutMs: number;

  constructor(url: string, deps: RpcChainDeps = {}) {
    this.url = url;
    this.fetchImpl = deps.fetch ?? globalThis.fetch;
    this.sleep = deps.sleep ?? ((milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds)));
    this.timeoutMs = deps.timeoutMs ?? REQUEST_TIMEOUT_MS;
  }

  async getBalance(address: string): Promise<bigint> {
    const result = await this.call('getBalance', [address, { commitment: 'confirmed' }]);
    const value = (result as { value?: unknown } | null)?.value;
    if (typeof value !== 'number' || !Number.isSafeInteger(value) || value < 0) {
      throw new ChainError('getBalance answered a balance that is not a whole number of lamports.', 'getBalance');
    }
    return BigInt(value);
  }

  async getAccountOwner(address: string): Promise<string | null> {
    const result = await this.call('getAccountInfo', [address, { encoding: 'base64', commitment: 'confirmed' }]);
    const value = (result as { value?: unknown } | null)?.value;
    if (value === null) {
      return null;
    }
    const owner = (value as { owner?: unknown } | null)?.owner;
    if (typeof owner !== 'string') {
      throw new ChainError('getAccountInfo answered an account without an owner.', 'getAccountInfo');
    }
    return owner;
  }

  /** One JSON-RPC call, with the tries of 13.7.3. */
  private async call(method: string, params: readonly unknown[]): Promise<unknown> {
    const tries = RETRY_DELAYS_MS.length + 1;
    let lastProblem = '';

    for (let attempt = 0; attempt < tries; attempt += 1) {
      const delay = RETRY_DELAYS_MS[attempt - 1];
      if (delay !== undefined) {
        await this.sleep(delay);
      }

      let response: Response;
      try {
        response = await this.fetchImpl(this.url, {
          method: 'POST',
          headers: { 'content-type': 'application/json' },
          body: JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }),
          signal: AbortSignal.timeout(this.timeoutMs),
        });
      } catch (error) {
        lastProblem = `a network error (${messageOf(error)})`;
        continue;
      }

      if (response.status === 429) {
        lastProblem = 'HTTP 429 (too many requests)';
        await response.text().catch(() => '');
        continue;
      }
      if (!response.ok) {
        throw new ChainError(`${method} answered HTTP ${response.status} ${response.statusText}.`, method);
      }

      let answer: RpcAnswer;
      try {
        answer = (await response.json()) as RpcAnswer;
      } catch {
        throw new ChainError(`${method} answered something that is not JSON.`, method);
      }
      if (answer.error !== undefined) {
        throw new ChainError(
          `${method} answered with error ${String(answer.error.code)}: ${String(answer.error.message)}.`,
          method,
        );
      }
      if (!('result' in answer)) {
        throw new ChainError(`${method} answered without a result.`, method);
      }
      return answer.result;
    }

    throw new ChainError(`${method} failed after ${tries} tries: ${lastProblem}.`, method);
  }
}

function messageOf(error: unknown): string {
  if (error instanceof Error) {
    if (error.name === 'TimeoutError') {
      return 'the devnet address did not answer in time';
    }
    return error.message;
  }
  return String(error);
}