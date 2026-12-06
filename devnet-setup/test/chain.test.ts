import { describe, expect, it } from 'vitest';

import { Keypair, SystemProgram, TransactionMessage, VersionedTransaction } from '@solana/web3.js';

import { ChainError } from '../src/errors.js';
import { RETRY_DELAYS_MS, RpcChain, isInsufficientSolError } from '../src/chain.js';
import { makeKey, type SetupKey } from '../src/key.js';
import { LockLostError } from '../src/lock.js';

const RPC = 'https://api.devnet.solana.com';
const WALLET = 'So11111111111111111111111111111111111111112';
const SYSTEM_PROGRAM = '11111111111111111111111111111111';
const OTHER_PROGRAM = 'DRaya7Kj3aMWQSy19kSjvmuwq9docCHofyP9kanQGaav';
const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA';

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

interface ChainDeps {
  readonly key?: SetupKey;
  readonly lockCheck?: () => void;
}

function chainWith(
  answer: (call: FetchCall) => Response | Promise<Response>,
  deps: ChainDeps = {},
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
    ...(deps.key === undefined ? {} : { key: deps.key }),
    ...(deps.lockCheck === undefined ? {} : { lockCheck: deps.lockCheck }),
  });
  return { chain, calls, delays };
}

function methodOf(call: FetchCall): string {
  return (JSON.parse(call.body) as { method: string }).method;
}

/** The answers of a token transaction: rent, blockhash, signature, status. */
function sendAnswer(call: FetchCall): Response {
  switch (methodOf(call)) {
    case 'getBalance':
      return jsonResponse({ result: { context: { slot: 1 }, value: 1_500_000_000 } });
    case 'getMinimumBalanceForRentExemption':
      return jsonResponse({ result: 1_000_000 });
    case 'getLatestBlockhash':
      return jsonResponse({
        result: { value: { blockhash: '11111111111111111111111111111111', lastValidBlockHeight: 1_000 } },
      });
    case 'sendTransaction':
      return jsonResponse({ result: '5'.repeat(88) });
    case 'getSignatureStatuses':
      return jsonResponse({ result: { value: [{ err: null, confirmationStatus: 'confirmed' }] } });
    case 'getBlockHeight':
      return jsonResponse({ result: 1 });
    default:
      return jsonResponse({ result: { context: { slot: 1 }, value: null } });
  }
}

describe('the lock check on the send path (13.7.2, 13.7.3)', () => {
  it('checks the lock inside the one send function, right before each send, and not before a read', async () => {
    const key = makeKey();
    const events: string[] = [];
    const { chain } = chainWith((call) => {
      events.push(methodOf(call));
      return sendAnswer(call);
    }, { key, lockCheck: () => events.push('lock check') });

    await chain.getBalance(WALLET);
    expect(events).toEqual(['getBalance']);

    events.length = 0;
    // Every transaction method goes through the same send function, so each of
    // them checks the lock with no code of its own.
    await chain.createMint(6, key.address);
    await chain.createMetadata(WALLET, 'DEXAGG Test Token 1', 'TST1', '');
    await chain.mintSupply(WALLET, WALLET, 1n);

    expect(events.filter((event) => event === 'lock check')).toHaveLength(3);
    // Each check is the last thing before its sendTransaction.
    for (let index = 0; index < events.length; index += 1) {
      if (events[index] === 'sendTransaction') {
        expect(events[index - 1]).toBe('lock check');
      }
    }
  });

  it('sends no transaction when the lock check fails', async () => {
    const key = makeKey();
    const { chain, calls } = chainWith(sendAnswer, {
      key,
      lockCheck: () => {
        throw new LockLostError('/tmp/dexagg-devnet/run.lock');
      },
    });

    await expect(chain.createMint(6, key.address)).rejects.toBeInstanceOf(LockLostError);

    expect(calls.map(methodOf)).not.toContain('sendTransaction');
  });

  it('sends no transaction of a later method when the lock check fails', async () => {
    const key = makeKey();
    const { chain, calls } = chainWith(sendAnswer, {
      key,
      lockCheck: () => {
        throw new LockLostError('/tmp/dexagg-devnet/run.lock');
      },
    });

    await expect(chain.mintSupply(WALLET, WALLET, 1n)).rejects.toBeInstanceOf(LockLostError);

    expect(calls.map(methodOf)).not.toContain('sendTransaction');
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

describe('finding too little SOL (13.7.6)', () => {
  it('finds the system program out of lamports in the logs of a refusal', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
    const logs = [
      `Program ${SYSTEM_PROGRAM} invoke [1]`,
      'Program log: Transfer: insufficient lamports 100, need 200000',
      `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
    ];

    expect(isInsufficientSolError(message, logs)).toBe(true);
  });

  it('finds the system program failure with 0x1 in the logs', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
    const logs = [
      `Program ${SYSTEM_PROGRAM} invoke [1]`,
      `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
    ];

    expect(isInsufficientSolError(message, logs)).toBe(true);
  });

  it('finds the text only in the message (the case that already worked)', () => {
    expect(isInsufficientSolError('insufficient lamports 100, need 200000')).toBe(true);
    expect(isInsufficientSolError('Transaction failed: insufficient lamports.')).toBe(true);
    expect(isInsufficientSolError('no record of a prior credit')).toBe(true);
    expect(isInsufficientSolError('Transfer: negative lamports')).toBe(true);
  });

  it('finds the text only in the logs, when the message says nothing', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';

    expect(isInsufficientSolError(message, ['Program log: insufficient lamports 1, need 2'])).toBe(true);
  });

  it('does not count 0x1 from another program as too little SOL', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
    const logs = [
      `Program ${OTHER_PROGRAM} invoke [1]`,
      `Program ${OTHER_PROGRAM} failed: custom program error: 0x1`,
    ];

    expect(isInsufficientSolError(message, logs)).toBe(false);
  });

  it('does not count SPL Token saying insufficient funds as too little SOL', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
    const logs = [
      `Program ${TOKEN_PROGRAM} invoke [1]`,
      'Program log: Error: insufficient funds',
      `Program ${TOKEN_PROGRAM} failed: custom program error: 0x1`,
    ];

    expect(isInsufficientSolError(message, logs)).toBe(false);
  });

  it('does not count a DEX saying insufficient liquidity as too little SOL', () => {
    const message = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1';
    const logs = [
      `Program ${OTHER_PROGRAM} invoke [1]`,
      'Program log: Error: insufficient liquidity',
      `Program ${OTHER_PROGRAM} failed: custom program error: 0x1`,
    ];

    expect(isInsufficientSolError(message, logs)).toBe(false);
  });

  it('does not count a bare 0x1 with no logs, because it names no program', () => {
    expect(isInsufficientSolError('custom program error: 0x1')).toBe(false);
  });

  it('does not count an unrelated error as too little SOL', () => {
    expect(isInsufficientSolError('The transaction was rejected: blockhash not found')).toBe(false);
    expect(isInsufficientSolError('getBalance answered HTTP 500', ['Program log: unknown error'])).toBe(false);
  });

  it('marks the ChainError of a refused send from the error logs', async () => {
    const key = makeKey();
    const answer = (call: FetchCall): Response => {
      switch (methodOf(call)) {
        case 'getMinimumBalanceForRentExemption':
          return jsonResponse({ result: 1_000_000 });
        case 'getLatestBlockhash':
          return jsonResponse({
            result: { value: { blockhash: '11111111111111111111111111111111', lastValidBlockHeight: 1_000 } },
          });
        case 'sendTransaction':
          return jsonResponse({
            error: {
              code: -32002,
              message: 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1',
              data: {
                logs: [
                  `Program ${SYSTEM_PROGRAM} invoke [1]`,
                  'Program log: Transfer: insufficient lamports 100, need 200000',
                  `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
                ],
              },
            },
          });
        default:
          return jsonResponse({ result: null });
      }
    };
    const { chain } = chainWith(answer, { key });

    const error = await chain.createMint(6, key.address).catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(ChainError);
    expect((error as ChainError).insufficientSol).toBe(true);
  });

  it('leaves insufficientSol false for a 0x1 refusal of another program', async () => {
    const key = makeKey();
    const answer = (call: FetchCall): Response => {
      switch (methodOf(call)) {
        case 'getMinimumBalanceForRentExemption':
          return jsonResponse({ result: 1_000_000 });
        case 'getLatestBlockhash':
          return jsonResponse({
            result: { value: { blockhash: '11111111111111111111111111111111', lastValidBlockHeight: 1_000 } },
          });
        case 'sendTransaction':
          return jsonResponse({
            error: {
              code: -32002,
              message: 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1',
              data: {
                logs: [`Program ${OTHER_PROGRAM} failed: custom program error: 0x1`],
              },
            },
          });
        default:
          return jsonResponse({ result: null });
      }
    };
    const { chain } = chainWith(answer, { key });

    const error = await chain.createMint(6, key.address).catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(ChainError);
    expect((error as ChainError).insufficientSol).toBe(false);
  });

  it('leaves insufficientSol false for SPL Token saying insufficient funds', async () => {
    const key = makeKey();
    const answer = (call: FetchCall): Response => {
      switch (methodOf(call)) {
        case 'getMinimumBalanceForRentExemption':
          return jsonResponse({ result: 1_000_000 });
        case 'getLatestBlockhash':
          return jsonResponse({
            result: { value: { blockhash: '11111111111111111111111111111111', lastValidBlockHeight: 1_000 } },
          });
        case 'sendTransaction':
          return jsonResponse({
            error: {
              code: -32002,
              message: 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1',
              data: {
                logs: [
                  `Program ${TOKEN_PROGRAM} invoke [1]`,
                  'Program log: Error: insufficient funds',
                  `Program ${TOKEN_PROGRAM} failed: custom program error: 0x1`,
                ],
              },
            },
          });
        default:
          return jsonResponse({ result: null });
      }
    };
    const { chain } = chainWith(answer, { key });

    const error = await chain.createMint(6, key.address).catch((caught: unknown) => caught);

    expect(error).toBeInstanceOf(ChainError);
    expect((error as ChainError).insufficientSol).toBe(false);
  });
});

describe('the lock check on the send path of a pool transaction (SOLANADEXA-95)', () => {
  /** A transaction of the shape the Orca SDK builds, for the send path. */
  function preparedTransaction(key: SetupKey): VersionedTransaction {
    const payer = Keypair.fromSecretKey(key.secretKey);
    const message = new TransactionMessage({
      payerKey: payer.publicKey,
      recentBlockhash: '11111111111111111111111111111111',
      instructions: [],
    }).compileToV0Message();
    return new VersionedTransaction(message);
  }

  it('sends an SDK-built pool transaction through the one send function, after the lock check', async () => {
    const key = makeKey();
    const events: string[] = [];
    const { chain } = chainWith((call) => {
      events.push(methodOf(call));
      return sendAnswer(call);
    }, { key, lockCheck: () => events.push('lock check') });

    const sent = await chain.sendAndConfirm(preparedTransaction(key), []);

    expect(sent.signature).toBe('5'.repeat(88));
    const sendAt = events.indexOf('sendTransaction');
    expect(sendAt).toBeGreaterThan(0);
    expect(events[sendAt - 1]).toBe('lock check');
  });

  it('sends no Orca pool transaction when the lock check fails before it', async () => {
    const key = makeKey();
    const { chain, calls } = chainWith(sendAnswer, {
      key,
      lockCheck: () => {
        throw new LockLostError('/tmp/dexagg-devnet/run.lock');
      },
    });

    await expect(chain.sendAndConfirm(preparedTransaction(key), [])).rejects.toBeInstanceOf(LockLostError);

    expect(calls.map(methodOf)).not.toContain('sendTransaction');
  });

  it('sends no Meteora pool transaction when the lock check fails before it', async () => {
    const key = makeKey();
    const payer = Keypair.fromSecretKey(key.secretKey);
    const instruction = SystemProgram.transfer({
      fromPubkey: payer.publicKey,
      toPubkey: payer.publicKey,
      lamports: 1,
    });
    const { chain, calls } = chainWith(sendAnswer, {
      key,
      lockCheck: () => {
        throw new LockLostError('/tmp/dexagg-devnet/run.lock');
      },
    });

    await expect(chain.sendAndConfirm([instruction], [])).rejects.toBeInstanceOf(LockLostError);

    expect(calls.map(methodOf)).not.toContain('sendTransaction');
  });
});