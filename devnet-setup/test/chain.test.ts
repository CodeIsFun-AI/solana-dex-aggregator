import { describe, expect, it } from 'vitest';

import { ChainError } from '../src/errors.js';
import { RETRY_DELAYS_MS, RpcChain, withLockCheck } from '../src/chain.js';
import { FakeChain } from './harness.js';

const RPC = 'https://api.devnet.solana.com';
const WALLET = 'So11111111111111111111111111111111111111112';

interface FetchCall {
  url: string;
  body: string;
}

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function chainWith(
  answer: (call: FetchCall) => Response | Promise<Response>,
): { chain: RpcChain; calls: FetchCall[]; delays: number[] } {
  const calls: FetchCall[] = [];
  const delays: number[] = [];
  const fetchImpl = (async (input: string | URL | Request, init?: RequestInit) => {
    const call = { url: String(input), body: String(init?.body ?? '') };
    calls.push(call);
    return answer(call);
  }) as typeof globalThis.fetch;
  const chain = new RpcChain(RPC, {
    fetch: fetchImpl,
    sleep: async (milliseconds) => {
      delays.push(milliseconds);
    },
  });
  return { chain, calls, delays };
}

describe('the lock check on the send path (13.7.2, 13.7.3)', () => {
  it('checks the lock before every transaction, and not before a read', async () => {
    const inner = new FakeChain();
    let checks = 0;
    const chain = withLockCheck(inner, () => {
      checks += 1;
    });

    await chain.getBalance(WALLET);
    expect(checks).toBe(0);

    await chain.createMint(6, WALLET);
    expect(checks).toBe(1);
    await chain.createMetadata(WALLET, 'DEXAGG Test Token 1', 'TST1', '');
    expect(checks).toBe(2);
    await chain.mintSupply(WALLET, WALLET, 1n);
    expect(checks).toBe(3);
  });

  it('sends no transaction when the lock is lost', async () => {
    const inner = new FakeChain();
    const chain = withLockCheck(inner, () => {
      throw new Error('lock lost');
    });

    await expect(chain.mintSupply(WALLET, WALLET, 1n)).rejects.toThrow(/lock lost/);
    expect(inner.calls).toEqual([]);
  });
});

describe('chain access over HTTP (13.7.3)', () => {
  it('sends a JSON-RPC POST to --rpc and reads the balance', async () => {
    const { chain, calls } = chainWith(() =>
      jsonResponse({ jsonrpc: '2.0', id: 1, result: { context: { slot: 1 }, value: 1_500_000_000 } }),
    );

    expect(await chain.getBalance(WALLET)).toBe(1_500_000_000n);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.url).toBe(RPC);
    const request = JSON.parse(calls[0]?.body ?? '{}') as { method: string; params: unknown[] };
    expect(request.method).toBe('getBalance');
    expect(request.params[0]).toBe(WALLET);
  });

  it('reads the owner of an account, and null when the account is not there', async () => {
    const present = chainWith(() =>
      jsonResponse({ result: { context: { slot: 1 }, value: { owner: 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA' } } }),
    );
    expect(await present.chain.getAccountOwner(WALLET)).toBe(
      'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA',
    );
    expect(JSON.parse(present.calls[0]?.body ?? '{}').method).toBe('getAccountInfo');

    const gone = chainWith(() => jsonResponse({ result: { context: { slot: 1 }, value: null } }));
    expect(await gone.chain.getAccountOwner(WALLET)).toBeNull();
  });

  it('tries again after HTTP 429 with waits of 0.5, 1, 2, and 4 s', async () => {
    let count = 0;
    const { chain, delays } = chainWith(() => {
      count += 1;
      return count < 5
        ? jsonResponse({ error: { code: -32005, message: 'too many requests' } }, 429)
        : jsonResponse({ result: { context: { slot: 1 }, value: 7 } });
    });

    expect(await chain.getBalance(WALLET)).toBe(7n);
    expect(delays).toEqual([...RETRY_DELAYS_MS]);
    expect(count).toBe(5);
  });

  it('tries again after a network error, and fails after the last try', async () => {
    let count = 0;
    const { chain, delays } = chainWith(() => {
      count += 1;
      throw new TypeError('fetch failed');
    });

    await expect(chain.getBalance(WALLET)).rejects.toBeInstanceOf(ChainError);
    expect(count).toBe(5);
    expect(delays).toEqual([...RETRY_DELAYS_MS]);
  });

  it('names the failed method in the error', async () => {
    const { chain } = chainWith(() => {
      throw new TypeError('fetch failed');
    });

    await expect(chain.getBalance(WALLET)).rejects.toThrow(/getBalance failed after 5 tries/);
  });

  it('stops at a JSON-RPC error without another try', async () => {
    let count = 0;
    const { chain, delays } = chainWith(() => {
      count += 1;
      return jsonResponse({ error: { code: -32602, message: 'Invalid param: WrongSize' } });
    });

    await expect(chain.getBalance(WALLET)).rejects.toThrow(/-32602: Invalid param: WrongSize/);
    expect(count).toBe(1);
    expect(delays).toEqual([]);
  });

  it('stops at an answer that is not JSON, with no other try', async () => {
    let count = 0;
    const { chain } = chainWith(() => {
      count += 1;
      return new Response('<html>gateway</html>', { status: 200 });
    });

    await expect(chain.getBalance(WALLET)).rejects.toThrow(/not JSON/);
    expect(count).toBe(1);
  });

  it('refuses a balance that is not a whole number of lamports', async () => {
    const { chain } = chainWith(() => jsonResponse({ result: { context: { slot: 1 }, value: '10' } }));

    await expect(chain.getBalance(WALLET)).rejects.toBeInstanceOf(ChainError);
  });

  it('reads the decimals and the supply of a mint as a bigint (6.2)', async () => {
    const data = Buffer.alloc(82);
    data.writeBigUInt64LE(1_000_000_000_000_000n, 36);
    data[44] = 6;
    const { chain } = chainWith(() =>
      jsonResponse({
        result: {
          context: { slot: 1 },
          value: {
            owner: 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA',
            data: [data.toString('base64'), 'base64'],
            lamports: 1,
          },
        },
      }),
    );

    expect(await chain.getMint(WALLET)).toEqual({ decimals: 6, supply: 1_000_000_000_000_000n });
  });

  it('reads the symbol of a Metaplex metadata account by the 6.2 rule', async () => {
    const name = Buffer.from('DEXAGG Test Token 1');
    const symbol = Buffer.from('TST1\u0000 ');
    const data = Buffer.concat([
      Buffer.from([4]),
      Buffer.alloc(32),
      Buffer.alloc(32),
      Buffer.from([name.length, 0, 0, 0]),
      name,
      Buffer.from([symbol.length, 0, 0, 0]),
      symbol,
    ]);
    const { chain } = chainWith(() =>
      jsonResponse({
        result: {
          context: { slot: 1 },
          value: {
            owner: 'metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s',
            data: [data.toString('base64'), 'base64'],
            lamports: 1,
          },
        },
      }),
    );

    const account = await chain.getMetadataAccount(WALLET);
    expect(account?.symbol).toBe('TST1');
  });
});