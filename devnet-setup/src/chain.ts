/**
 * The only place where the tool talks to the chain (architecture.md 13.7.3).
 *
 * HTTP to `--rpc` only, no WebSocket. An HTTP 429 or a network error is tried
 * again after 0.5, 1, 2, and 4 s; after that the call fails. A sent transaction
 * is confirmed by polling `getSignatureStatuses` until it is confirmed, never
 * over a WebSocket. Automated tests replace this module with a fake chain
 * (`technical-standards.md` 14).
 *
 * The token operations of 13.7.4 (mint, metadata, supply) also live here: they
 * build and sign the transactions, and every chain call goes through this
 * module.
 */

import { getCreateMetadataAccountV3InstructionDataSerializer } from '@metaplex-foundation/mpl-token-metadata';
import { none } from '@metaplex-foundation/umi';
import {
  MINT_SIZE,
  TOKEN_PROGRAM_ID,
  createAssociatedTokenAccountInstruction,
  createInitializeMint2Instruction,
  createMintToInstruction,
  getAssociatedTokenAddressSync,
} from '@solana/spl-token';
import {
  Connection,
  Keypair,
  PublicKey,
  SystemProgram,
  TransactionInstruction,
  TransactionMessage,
  VersionedTransaction,
  type Signer,
} from '@solana/web3.js';

import { ChainError, Stop } from './errors.js';
import type { SetupKey } from './key.js';
import { DEVNET_DEX_PROGRAMS, METAPLEX_METADATA_PROGRAM, SPL_TOKEN_PROGRAM } from './programs.js';
import {
  createOrcaPool as makeOrcaPool,
  loadOrca,
  openOrcaPosition as makeOrcaPosition,
  orcaPoolAddresses,
  type OrcaSender,
} from './orca.js';
import {
  createMeteoraPool as makeMeteoraPool,
  meteoraPairAddress,
  openMeteoraPosition as makeMeteoraPosition,
  type MeteoraSender,
} from './meteora.js';

/** The decimals and supply of a mint. */
export interface MintInfo {
  readonly decimals: number;
  readonly supply: bigint;
}

/** One token of a pool to make. */
export interface PoolToken {
  readonly address: string;
  /** The mint's decimals (6 for every test token, 13.7.4). */
  readonly decimals: number;
}

/** One extra account made beside a pool, such as its market or its position. */
export interface MadePoolAccount {
  readonly name: 'market' | 'position';
  readonly address: string;
  /** The program that owns the account. */
  readonly program: string;
}

/** A pool the chain made, with the extra accounts made beside it. */
export interface MadePool {
  readonly address: string;
  readonly accounts: readonly MadePoolAccount[];
}

/** The chain calls and token steps the run needs. */
export interface Chain {
  /** The balance of an address, in lamports. */
  getBalance(address: string): Promise<bigint>;

  /** The program that owns an account, or null when the account is not there. */
  getAccountOwner(address: string): Promise<string | null>;

  /** The decimals and supply of a mint, or null when there is no mint there. */
  getMint(address: string): Promise<MintInfo | null>;

  /** The amount of `owner`'s token account for the mint, or null when it is not there. */
  getTokenAccountAmount(mint: string, owner: string): Promise<bigint | null>;

  /** The mint's Metaplex metadata account (6.2), or null when there is none. */
  getMetadataAccount(mint: string): Promise<{ address: string; symbol: string } | null>;

  /** Makes a mint with the given decimals and authority; returns its address. */
  createMint(decimals: number, authority: string): Promise<string>;

  /** Makes the Metaplex metadata account of the mint; returns its address. */
  createMetadata(mint: string, name: string, symbol: string, uri: string): Promise<string>;

  /** Makes `owner`'s token account for the mint when it is missing, then mints `amount` base units. */
  mintSupply(mint: string, owner: string, amount: bigint): Promise<void>;

  /** Makes the Orca Whirlpool of pool 3 with the devnet config and tick spacing 64 (13.7.4). */
  createOrcaPool(tokens: readonly [PoolToken, PoolToken]): Promise<MadePool>;

  /** Opens the test position of pool 3 with its tick arrays (13.7.4). */
  openOrcaPosition(poolAddress: string): Promise<MadePoolAccount>;

  /** Makes the Meteora DLMM pair of pool 5 on the devnet preset (13.7.4). */
  createMeteoraPool(tokens: readonly [PoolToken, PoolToken]): Promise<MadePool>;

  /** Opens the test position of pool 5 (bins -30 to 30, spot shape, 13.7.4). */
  openMeteoraPosition(poolAddress: string): Promise<MadePoolAccount>;
}

/** The waits before the 2nd, 3rd, 4th, and 5th try (13.7.3). */
export const RETRY_DELAYS_MS = [500, 1000, 2000, 4000] as const;

/** One call may not hang forever. */
const REQUEST_TIMEOUT_MS = 20_000;

/** How long to wait between two reads of a sent transaction's status. */
const CONFIRM_POLL_MS = 1_000;

/** A last guard, so a status loop cannot run forever. */
const CONFIRM_MAX_POLLS = 120;

/** What the chain module may be given instead, for tests. */
export interface RpcChainDeps {
  readonly fetch?: typeof globalThis.fetch;
  readonly sleep?: (milliseconds: number) => Promise<void>;
  readonly timeoutMs?: number;
  /**
   * Checks the run's lock (13.7.2). The chain calls it right before every
   * `sendTransaction`, inside the one function that sends a transaction, so
   * no step and no new transaction method can skip it.
   */
  readonly lockCheck?: () => void;
}

interface RpcAnswer {
  readonly result?: unknown;
  readonly error?: {
    readonly code?: unknown;
    readonly message?: unknown;
    /** Some providers put the simulation logs of a refused transaction here. */
    readonly data?: { readonly logs?: unknown };
  };
}

interface AccountInfo {
  readonly owner: string;
  readonly data: Uint8Array;
}

interface SignatureStatus {
  readonly err: unknown;
  readonly confirmationStatus?: string;
  readonly confirmations?: number | null;
}

/** The rent address of the system program. */
const RENT_SYSVAR = 'SysvarRent111111111111111111111111111111111';

/**
 * The real chain: JSON-RPC over HTTP to the devnet address.
 */
export class RpcChain implements Chain {
  private readonly url: string;
  private readonly key: SetupKey | null;
  private readonly fetchImpl: typeof globalThis.fetch;
  private readonly sleep: (milliseconds: number) => Promise<void>;
  private readonly timeoutMs: number;
  private readonly lockCheck: (() => void) | null;
  /**
   * The web3.js connection of the Orca and Meteora SDKs, made only when a pool
   * is made. It reads the same `--rpc` address; every transaction the SDK
   * builds is sent through `sendAndConfirm` below.
   */
  private web3: Connection | null = null;

  constructor(url: string, deps: RpcChainDeps & { readonly key?: SetupKey } = {}) {
    this.url = url;
    this.key = deps.key ?? null;
    this.fetchImpl = deps.fetch ?? globalThis.fetch;
    this.sleep = deps.sleep ?? ((milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds)));
    this.timeoutMs = deps.timeoutMs ?? REQUEST_TIMEOUT_MS;
    this.lockCheck = deps.lockCheck ?? null;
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
    const account = await this.getAccount(address);
    return account?.owner ?? null;
  }

  async getMint(address: string): Promise<MintInfo | null> {
    const account = await this.getAccount(address);
    if (account === null || account.owner !== SPL_TOKEN_PROGRAM || account.data.length < 82) {
      return null;
    }
    const data = Buffer.from(account.data);
    const supply = data.readBigUInt64LE(36);
    const decimals = data[44] as number;
    return { decimals, supply };
  }

  async getTokenAccountAmount(mint: string, owner: string): Promise<bigint | null> {
    const account = await this.getAccount(associatedTokenAddress(mint, owner));
    if (account === null || account.owner !== SPL_TOKEN_PROGRAM || account.data.length < 72) {
      return null;
    }
    return Buffer.from(account.data).readBigUInt64LE(64);
  }

  async getMetadataAccount(mint: string): Promise<{ address: string; symbol: string } | null> {
    const address = metadataAddress(mint);
    const account = await this.getAccount(address);
    if (account === null || account.owner !== METAPLEX_METADATA_PROGRAM) {
      return null;
    }
    return { address, symbol: symbolFromMetadata(account.data) ?? '' };
  }

  async createMint(decimals: number, authority: string): Promise<string> {
    const keypair = this.signer();
    const mintKeypair = Keypair.generate();
    const rent = await this.getMinimumBalanceForRentExemption(BigInt(MINT_SIZE));
    const instructions = [
      SystemProgram.createAccount({
        fromPubkey: keypair.publicKey,
        newAccountPubkey: mintKeypair.publicKey,
        lamports: Number(rent),
        space: MINT_SIZE,
        programId: TOKEN_PROGRAM_ID,
      }),
      createInitializeMint2Instruction(
        mintKeypair.publicKey,
        decimals,
        new PublicKey(authority),
        null,
        TOKEN_PROGRAM_ID,
      ),
    ];

    const address = mintKeypair.publicKey.toBase58();
    const sent = await this.sendAndConfirm(instructions, [mintKeypair]);
    if (!sent.confirmed && (await this.getMint(address)) === null) {
      throw new ChainError(
        `The create mint transaction ${sent.signature} was not confirmed before its blockhash expired.`,
        'createMint',
      );
    }
    return address;
  }

  async createMetadata(mint: string, name: string, symbol: string, uri: string): Promise<string> {
    const keypair = this.signer();
    const mintKey = new PublicKey(mint);
    const address = metadataAddress(mint);
    const data = getCreateMetadataAccountV3InstructionDataSerializer().serialize({
      data: {
        name,
        symbol,
        uri,
        sellerFeeBasisPoints: 0,
        creators: none(),
        collection: none(),
        uses: none(),
      },
      isMutable: true,
      collectionDetails: none(),
    });
    const instruction = new TransactionInstruction({
      programId: new PublicKey(METAPLEX_METADATA_PROGRAM),
      keys: [
        { pubkey: new PublicKey(address), isSigner: false, isWritable: true },
        { pubkey: mintKey, isSigner: false, isWritable: false },
        { pubkey: keypair.publicKey, isSigner: true, isWritable: false },
        { pubkey: keypair.publicKey, isSigner: true, isWritable: true },
        { pubkey: keypair.publicKey, isSigner: false, isWritable: false },
        { pubkey: SystemProgram.programId, isSigner: false, isWritable: false },
        { pubkey: new PublicKey(RENT_SYSVAR), isSigner: false, isWritable: false },
      ],
      data: Buffer.from(data),
    });

    const sent = await this.sendAndConfirm([instruction], []);
    if (!sent.confirmed && (await this.getAccountOwner(address)) !== METAPLEX_METADATA_PROGRAM) {
      throw new ChainError(
        `The create metadata transaction ${sent.signature} was not confirmed before its blockhash expired.`,
        'createMetadata',
      );
    }
    return address;
  }

  async mintSupply(mint: string, owner: string, amount: bigint): Promise<void> {
    const keypair = this.signer();
    const mintKey = new PublicKey(mint);
    const account = associatedTokenAddress(mint, owner);
    const instructions: TransactionInstruction[] = [];
    if ((await this.getTokenAccountAmount(mint, owner)) === null) {
      instructions.push(
        createAssociatedTokenAccountInstruction(keypair.publicKey, new PublicKey(account), new PublicKey(owner), mintKey),
      );
    }
    instructions.push(createMintToInstruction(mintKey, new PublicKey(account), keypair.publicKey, amount));

    const sent = await this.sendAndConfirm(instructions, []);
    if (!sent.confirmed) {
      const made = await this.getTokenAccountAmount(mint, owner);
      if (made === null || made < amount) {
        throw new ChainError(
          `The mint transaction ${sent.signature} was not confirmed before its blockhash expired.`,
          'mintSupply',
        );
      }
    }
  }

  /** Makes the Orca Whirlpool of pool 3, unless it is already on the chain. */
  async createOrcaPool(tokens: readonly [PoolToken, PoolToken]): Promise<MadePool> {
    try {
      const existing = await this.existingPool(orcaPoolAddresses(tokens), DEVNET_DEX_PROGRAMS['Orca Whirlpools']);
      if (existing !== null) {
        return existing;
      }
      return await makeOrcaPool(this.orcaClient(), tokens, this.orcaSender());
    } catch (error) {
      throw asPoolError(error, 'createOrcaPool');
    }
  }

  async openOrcaPosition(poolAddress: string): Promise<MadePoolAccount> {
    try {
      return await makeOrcaPosition(this.orcaClient(), poolAddress, this.orcaSender());
    } catch (error) {
      throw asPoolError(error, 'openOrcaPosition');
    }
  }

  /** Makes the Meteora pair of pool 5, unless it is already on the chain. */
  async createMeteoraPool(tokens: readonly [PoolToken, PoolToken]): Promise<MadePool> {
    try {
      const existing = await this.existingPool(
        [meteoraPairAddress(tokens)],
        DEVNET_DEX_PROGRAMS['Meteora DLMM'],
      );
      if (existing !== null) {
        return existing;
      }
      return await makeMeteoraPool(this.connection(), this.signer(), tokens, this.meteoraSender());
    } catch (error) {
      throw asPoolError(error, 'createMeteoraPool');
    }
  }

  async openMeteoraPosition(poolAddress: string): Promise<MadePoolAccount> {
    try {
      return await makeMeteoraPosition(this.connection(), this.signer(), poolAddress, this.meteoraSender());
    } catch (error) {
      throw asPoolError(error, 'openMeteoraPosition');
    }
  }

  /**
   * An existing pool of these addresses, when its account is on devnet with
   * the DEX's program as owner.
   *
   * The pool account is a PDA, so its address is known before it exists. When
   * a run stopped after the pool transaction and before it saved the record,
   * the next run records the pool instead of failing to make it again
   * (13.7.5).
   */
  private async existingPool(addresses: readonly string[], program: string): Promise<MadePool | null> {
    for (const address of addresses) {
      if ((await this.getAccountOwner(address)) === program) {
        return { address, accounts: [] };
      }
    }
    return null;
  }

  /** The Orca SDK client of the run's `--rpc` address and key. */
  private orcaClient(): ReturnType<typeof loadOrca> {
    return loadOrca(this.connection(), this.signer());
  }

  /** The web3.js connection of the two pool SDKs, reading the `--rpc` address. */
  private connection(): Connection {
    this.web3 ??= new Connection(this.url, 'confirmed');
    return this.web3;
  }

  /** Sends an Orca transaction it built through the one send function. */
  private orcaSender(): OrcaSender {
    return async (transaction, signers) => {
      await this.sendAndConfirm(transaction, signers);
    };
  }

  /** Sends a Meteora transaction it built through the one send function. */
  private meteoraSender(): MeteoraSender {
    return async (instructions, signers) => {
      await this.sendAndConfirm(instructions, signers);
    };
  }

  /** The key that signs the token transactions. */
  private signer(): Keypair {
    if (this.key === null) {
      throw new ChainError('The setup key is not available for a transaction.', 'sign');
    }
    return Keypair.fromSecretKey(this.key.secretKey);
  }

  /** The rent-exempt lamports of an account of `space` bytes. */
  private async getMinimumBalanceForRentExemption(space: bigint): Promise<bigint> {
    const result = await this.call('getMinimumBalanceForRentExemption', [Number(space)]);
    if (typeof result !== 'number' || !Number.isSafeInteger(result) || result < 0) {
      throw new ChainError(
        'getMinimumBalanceForRentExemption answered something that is not lamports.',
        'getMinimumBalanceForRentExemption',
      );
    }
    return BigInt(result);
  }

  /** The owner and the data of an account, or null when it is not there. */
  private async getAccount(address: string): Promise<AccountInfo | null> {
    const result = await this.call('getAccountInfo', [address, { encoding: 'base64', commitment: 'confirmed' }]);
    const value = (result as { value?: unknown } | null)?.value;
    if (value === null || value === undefined) {
      return null;
    }
    const owner = (value as { owner?: unknown }).owner;
    const data = (value as { data?: unknown }).data;
    if (typeof owner !== 'string') {
      throw new ChainError('getAccountInfo answered an account without an owner.', 'getAccountInfo');
    }
    if (data === undefined) {
      return { owner, data: Buffer.alloc(0) };
    }
    if (!Array.isArray(data) || typeof data[0] !== 'string') {
      throw new ChainError('getAccountInfo answered an account in an unknown form.', 'getAccountInfo');
    }
    return { owner, data: Buffer.from(data[0] as string, 'base64') };
  }

  /**
   * Builds (or takes), signs, sends one transaction, and waits for its
   * confirmation (13.7.3).
   *
   * This is the one function that sends a transaction, so the lock check here
   * covers every transaction of every step, also the Orca and Meteora pool
   * transactions of SOLANADEXA-95 and any later transaction method (13.7.2).
   */
  async sendAndConfirm(
    transaction: VersionedTransaction,
    extraSigners?: readonly Signer[],
  ): Promise<{ signature: string; confirmed: boolean }>;
  async sendAndConfirm(
    instructions: readonly TransactionInstruction[],
    extraSigners?: readonly Signer[],
  ): Promise<{ signature: string; confirmed: boolean }>;
  async sendAndConfirm(
    input: VersionedTransaction | readonly TransactionInstruction[],
    extraSigners: readonly Signer[] = [],
  ): Promise<{ signature: string; confirmed: boolean }> {
    const keypair = this.signer();
    const latest = await this.call('getLatestBlockhash', [{ commitment: 'confirmed' }]);
    const value = (latest as { value?: { blockhash?: unknown; lastValidBlockHeight?: unknown } }).value;
    if (typeof value?.blockhash !== 'string' || typeof value.lastValidBlockHeight !== 'number') {
      throw new ChainError('getLatestBlockhash answered no blockhash.', 'getLatestBlockhash');
    }

    let transaction: VersionedTransaction;
    if (input instanceof VersionedTransaction) {
      // A transaction the Orca SDK built: give it this run's blockhash and sign
      // it again, so a signature of a replaced blockhash is never sent.
      transaction = input;
      transaction.message.recentBlockhash = value.blockhash;
      transaction.signatures = new Array<Uint8Array>(
        transaction.message.header.numRequiredSignatures,
      ).fill(new Uint8Array(64));
      transaction.sign([keypair, ...extraSigners]);
    } else {
      const message = new TransactionMessage({
        payerKey: keypair.publicKey,
        recentBlockhash: value.blockhash,
        instructions: [...input],
      }).compileToV0Message();
      transaction = new VersionedTransaction(message);
      transaction.sign([keypair, ...extraSigners]);
    }

    // The lock check of 13.7.2, right before the send: a run that lost its lock
    // sends nothing more. The check throws the "Lock lost" stop of 13.7.6.
    this.lockCheck?.();

    const encoded = Buffer.from(transaction.serialize()).toString('base64');
    const signature = await this.call('sendTransaction', [
      encoded,
      { encoding: 'base64', preflightCommitment: 'confirmed' },
    ]);
    if (typeof signature !== 'string') {
      throw new ChainError('sendTransaction answered no signature.', 'sendTransaction');
    }

    const confirmed = await this.waitForSignature(signature, BigInt(value.lastValidBlockHeight));
    return { signature, confirmed };
  }

  /** Polls the signature until it is confirmed or its blockhash is too old (13.7.3). */
  private async waitForSignature(signature: string, lastValidBlockHeight: bigint): Promise<boolean> {
    for (let poll = 0; poll < CONFIRM_MAX_POLLS; poll += 1) {
      const status = await this.signatureStatus(signature);
      if (status !== null) {
        if (status.err !== null && status.err !== undefined) {
          const detail = JSON.stringify(status.err);
          throw new ChainError(
            `The transaction ${signature} failed: ${detail}.`,
            'sendTransaction',
            isInsufficientText(detail),
          );
        }
        if (
          status.confirmationStatus === 'confirmed' ||
          status.confirmationStatus === 'finalized' ||
          status.confirmations === null
        ) {
          return true;
        }
      }

      const height = await this.call('getBlockHeight', [{ commitment: 'confirmed' }]);
      if (typeof height !== 'number') {
        throw new ChainError('getBlockHeight answered no height.', 'getBlockHeight');
      }
      if (BigInt(height) > lastValidBlockHeight) {
        return false;
      }
      await this.sleep(CONFIRM_POLL_MS);
    }
    return false;
  }

  /** The status of a signature, or null while the chain does not know it yet. */
  private async signatureStatus(signature: string): Promise<SignatureStatus | null> {
    const result = await this.call('getSignatureStatuses', [[signature], { searchTransactionHistory: true }]);
    const value = (result as { value?: unknown }).value;
    if (!Array.isArray(value)) {
      throw new ChainError('getSignatureStatuses answered no list.', 'getSignatureStatuses');
    }
    const status = value[0] as SignatureStatus | null | undefined;
    return status ?? null;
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
        const text = `${method} answered with error ${String(answer.error.code)}: ${String(answer.error.message)}.`;
        throw new ChainError(text, method, isInsufficientSolError(text, logsOf(answer.error)));
      }
      if (!('result' in answer)) {
        throw new ChainError(`${method} answered without a result.`, method);
      }
      return answer.result;
    }

    throw new ChainError(`${method} failed after ${tries} tries: ${lastProblem}.`, method);
  }
}

/** The Metaplex metadata account of a mint (6.2). */
function metadataAddress(mint: string): string {
  const program = new PublicKey(METAPLEX_METADATA_PROGRAM);
  const [address] = PublicKey.findProgramAddressSync(
    [Buffer.from('metadata'), program.toBuffer(), new PublicKey(mint).toBuffer()],
    program,
  );
  return address.toBase58();
}

/** The associated token account of `owner` for `mint`. */
function associatedTokenAddress(mint: string, owner: string): string {
  return getAssociatedTokenAddressSync(new PublicKey(mint), new PublicKey(owner)).toBase58();
}

/** The symbol of a Metaplex metadata account by the 6.2 rule, or null when it is too short. */
function symbolFromMetadata(data: Uint8Array): string | null {
  const bytes = Buffer.from(data);
  let offset = 1 + 32 + 32;
  const nameLength = readU32(bytes, offset);
  if (nameLength === null) {
    return null;
  }
  offset += 4 + nameLength;
  const symbolLength = readU32(bytes, offset);
  if (symbolLength === null) {
    return null;
  }
  offset += 4;
  if (offset + symbolLength > bytes.length) {
    return null;
  }
  return bytes.subarray(offset, offset + symbolLength).toString('utf8').replace(/^[\u0000 ]+|[\u0000 ]+$/g, '');
}

/** A little-endian u32 at `offset`, or null when it does not fit. */
function readU32(bytes: Buffer, offset: number): number | null {
  if (offset + 4 > bytes.length) {
    return null;
  }
  return bytes.readUInt32LE(offset);
}

/** The system program, whose `custom program error: 0x1` is too little SOL. */
const SYSTEM_PROGRAM_ID = SystemProgram.programId.toBase58();

/**
 * True when a refused transaction means the payer has too little SOL
 * (architecture.md 13.7.6).
 *
 * The error message or one of its logs may say so. In the message the text may
 * be the system program's own words ("insufficient lamports", "no record of a
 * prior credit", "negative lamports"). In the logs only words about SOL count:
 * the system program's "insufficient lamports" line and its `custom program
 * error: 0x1`, which counts only when the system program is named in the same
 * log line. Another program's "insufficient funds" (SPL Token: too few tokens)
 * or "insufficient liquidity" (a DEX) is not too little SOL.
 *
 * @param message the error message of the refused call
 * @param logs the simulation logs of the refused transaction, when the provider
 *   gives them (`error.data.logs`)
 */
export function isInsufficientSolError(message: string, logs: readonly string[] = []): boolean {
  if (isInsufficientText(message)) {
    return true;
  }
  return logs.some((line) => isInsufficientSolText(line) || isSystemProgramOutOfLamports(line));
}

/** True when an error text means the key has too little SOL for the transaction. */
function isInsufficientText(text: string): boolean {
  return /insufficient|no record of a prior credit|negative lamports/i.test(text);
}

/**
 * True when a log line says the key has too little SOL.
 *
 * A plain "insufficient" is not enough here: SPL Token says "insufficient
 * funds" for too few tokens, and a DEX says "insufficient liquidity". Only
 * words about SOL count.
 */
function isInsufficientSolText(line: string): boolean {
  return /insufficient lamports|no record of a prior credit|negative lamports/i.test(line);
}

/** True when a log line is the system program's failure with too few lamports. */
function isSystemProgramOutOfLamports(line: string): boolean {
  return line.includes(SYSTEM_PROGRAM_ID) && /failed: custom program error: 0x1\b/i.test(line);
}

/** The logs of a JSON-RPC error, when the provider puts a list of strings there. */
function logsOf(error: { readonly data?: { readonly logs?: unknown } }): string[] {
  const logs = error.data?.logs;
  if (!Array.isArray(logs)) {
    return [];
  }
  return logs.filter((line): line is string => typeof line === 'string');
}

/**
 * Turns an error of the Orca or Meteora SDK into a chain error of the step.
 *
 * A planned stop (a lost lock) and a chain error keep their own message; the
 * other errors of the SDK become a chain error, so the run gives the "chain
 * call failed" message that names the step (13.7.6).
 */
function asPoolError(error: unknown, method: string): unknown {
  if (error instanceof Stop || error instanceof ChainError) {
    return error;
  }
  return new ChainError(`The DEX SDK failed: ${messageOf(error)}`, method);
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
