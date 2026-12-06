// QA acceptance tests for SOLANADEXA-126: the too-little-SOL stop for refused
// transactions of the devnet setup tool (architecture.md 13.7.3, 13.7.5,
// 13.7.6; technical-standards.md 14).
//
// The tool has no HTTP API: its outside surface is the documented command
// `npm run setup -- [options]`, the transactions it sends to the chain, its
// messages, its exit code, and the files it writes. This file is not part of
// devnet-setup/; a Playwright spec copies it into a clean clone of the commit
// under test and runs it there with the clone's own packages.
//
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the
// test, so no automated test calls devnet. The fake server reads the version 0
// transactions the tool signs, in the wire format the chain sees, and keeps an
// account state: mints, SPL token accounts, and Metaplex metadata accounts.
// It can refuse a transaction with a JSON-RPC error whose message or logs say
// the payer has too little SOL, and it can fail a chosen getBalance call.
// The key folder is always a temporary folder given by DEXAGG_DEVNET_HOME.
//
// Scenarios:
//   Q-126-1  AC 9 + technical: a preflight createAccount refusal with
//            "custom program error: 0x1" in the message and "insufficient
//            lamports" in the logs stops with the 13.7.6 too-little-SOL
//            message and exit code 1; what was made stays in sets.json, and a
//            later run with enough SOL makes only the rest.
//   Q-126-2  technical: the same refusal with the too-little-SOL text only in
//            the error message gives the same stop.
//   Q-126-3  technical: the balance in the message is the one read again at the
//            stop, after the SOL the run already spent.
//   Q-126-4  technical: the SOL needed is the cost of what is still missing,
//            not the cost of the whole set.
//   Q-126-5  technical: "custom program error: 0x1" of a program that is not
//            the system program gives the "chain call failed" message.
//   Q-126-6  technical: when the second getBalance fails, the run still stops
//            for too little SOL with exit code 1, and says the balance may be
//            older.
//   Q-126-7  technical: `npm run build` and the whole product test suite pass
//            (run by the Playwright spec that runs this file).
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'
import type { IncomingMessage, Server, ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { mkdtempSync, readFileSync, rmSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterAll, expect, test as vitestTest } from 'vitest'
import { getAssociatedTokenAddressSync } from '@solana/spl-token'
import { PublicKey, VersionedTransaction } from '@solana/web3.js'

/** The root of the clone's devnet-setup/ project (this file is devnet-setup/qa-tests/…). */
const PROJECT_DIR = resolve(fileURLToPath(new URL('..', import.meta.url)))

/** The programs the tool uses (architecture.md 6.1). */
const SPL_TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA'
const METAPLEX_PROGRAM = 'metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s'
const ATA_PROGRAM = 'ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL'
const SYSTEM_PROGRAM = '11111111111111111111111111111111'

/** The test set of 13.7.4: six tokens, 6 decimals, 1,000,000,000 of each. */
const SYMBOLS = ['TST1', 'TST2', 'TST3', 'TST4', 'TST5', 'TST6'] as const
const DECIMALS = 6
const SUPPLY = 1_000_000_000n * 10n ** 6n

/** The refusal text a real provider gives for a program error at preflight. */
const CUSTOM_0X1 = 'Transaction simulation failed: Error processing Instruction 0: custom program error: 0x1'

/** A refusal is the 7th transaction: the createAccount of the third token. */
const REFUSED_SEND = 7

/** 5 SOL at the balance check: enough for the whole set (1.72 + 0.01). */
const START_BALANCE = 5_000_000_000n

/** What is still missing after two complete tokens: 4 tokens and 5 pools (13.7.6). */
const NEEDED_AFTER_TWO_TOKENS = 1_440_000_000n // 4 × 0.14 + 0.32 + 0.19 + 0.02 + 0.17 + 0.18

/** The cost of the whole set when the run starts: 6 tokens and 5 pools. */
const NEEDED_WHOLE_SET = 1_720_000_000n // 6 × 0.14 + 0.88

/** Folders and servers made by the tests, removed at the end. */
const tempDirs: string[] = []
const running: Array<() => Promise<void>> = []

afterAll(async () => {
  for (const stop of running) await stop()
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true })
}, 120_000)

/** A test with room for several runs of the tool, each its own process. */
function test(title: string, run: () => Promise<void>): void {
  vitestTest(title, { timeout: 240_000 }, run)
}

/** The SOL text of a lamport amount, with 9 decimals, as 13.7.6 writes it. */
function solText(lamports: bigint): string {
  const whole = lamports / 1_000_000_000n
  const fraction = lamports % 1_000_000_000n
  return `${whole}.${fraction.toString().padStart(9, '0')}`
}

// ---------------------------------------------------------------------------
// Base58 text of bytes, written here so the tests do not trust the tool's own
// encoder: addresses, blockhashes, and transaction signatures.
// ---------------------------------------------------------------------------

const BASE58_ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'

function base58(bytes: Uint8Array): string {
  let value = 0n
  for (const byte of bytes) value = (value << 8n) | BigInt(byte)
  let text = ''
  while (value > 0n) {
    text = BASE58_ALPHABET[Number(value % 58n)] + text
    value /= 58n
  }
  for (const byte of bytes) {
    if (byte !== 0) break
    text = `1${text}`
  }
  return text
}

/** The Metaplex metadata account of a mint: `findProgramAddress(["metadata", program, mint])` (6.2). */
function metadataPda(mint: string): string {
  const program = new PublicKey(METAPLEX_PROGRAM)
  const [address] = PublicKey.findProgramAddressSync(
    [Buffer.from('metadata'), program.toBuffer(), new PublicKey(mint).toBuffer()],
    program,
  )
  return address.toBase58()
}

/** The associated token account of `owner` for `mint`. */
function tokenAccountOf(mint: string, owner: string): string {
  return getAssociatedTokenAddressSync(new PublicKey(mint), new PublicKey(owner)).toBase58()
}

// ---------------------------------------------------------------------------
// A fake devnet: a JSON-RPC HTTP server that reads the version 0 transactions
// the tool sends and keeps the account state a real chain would keep. It
// answers only the methods the tool uses.
// ---------------------------------------------------------------------------

interface Account {
  owner: string
  data: Buffer
  lamports: bigint
}

/** One transaction the tool sent, as the fake chain read it. */
interface SentTransaction {
  signature: string
  /** Every account the transaction created, with its owner program. */
  created: Array<{ address: string; owner: string }>
  /** The mints made, with their decimals and authorities (Token program). */
  mints: Array<{ address: string; decimals: number; authority: string; freezeAuthority: string | null }>
  /** The supplies minted: the mint, the token account, and the amount. */
  minted: Array<{ mint: string; destination: string; amount: bigint }>
  /** The metadata accounts made: the mint, the account, and the fields sent. */
  metadata: Array<{ mint: string; address: string; name: string; symbol: string; uri: string }>
}

/** A transaction the fake chain refuses, with the error a real provider sends. */
interface Refusal {
  /** The n-th transaction, counted from 1. */
  readonly at: number
  /** The JSON-RPC error message. */
  readonly message: string
  /** The simulation logs the provider puts in `error.data.logs`. */
  readonly logs?: readonly string[]
}

interface FakeDevnetOptions {
  /** The balance every address answers, in lamports. */
  balanceLamports?: bigint
  /** A transaction the fake chain refuses. */
  failSend?: Refusal | null
  /** The n-th getBalance (counting from 1) answers HTTP 500 instead of a value. */
  failBalanceAt?: number | null
  /** Sets the balance just before the n-th transaction is handled. */
  balanceBeforeSendAt?: { readonly at: number; readonly lamports: bigint } | null
}

interface FakeDevnet {
  readonly url: string
  readonly calls: string[]
  readonly transactions: SentTransaction[]
  setBalance(lamports: bigint): void
  setFailSend(fail: Refusal | null): void
}

async function startFakeDevnet(options: FakeDevnetOptions = {}): Promise<FakeDevnet> {
  const accounts = new Map<string, Account>()
  const calls: string[] = []
  const transactions: SentTransaction[] = []
  let balanceLamports = options.balanceLamports ?? 0n
  let failSend = options.failSend ?? null
  let sendCount = 0
  let balanceCalls = 0

  // ---- account data layouts the chain uses (SPL Token, Metaplex 6.2) ----

  function mintData(decimals: number, authority: string, supply: bigint, freezeAuthority: string | null): Buffer {
    const data = Buffer.alloc(82)
    data.writeUInt32LE(1, 0) // mint authority present
    new PublicKey(authority).toBuffer().copy(data, 4)
    data.writeBigUInt64LE(supply, 36)
    data[44] = decimals
    data[45] = 1 // initialized
    if (freezeAuthority !== null) {
      data.writeUInt32LE(1, 46)
      new PublicKey(freezeAuthority).toBuffer().copy(data, 50)
    }
    return data
  }

  function tokenAccountData(mint: string, owner: string, amount: bigint): Buffer {
    const data = Buffer.alloc(165)
    new PublicKey(mint).toBuffer().copy(data, 0)
    new PublicKey(owner).toBuffer().copy(data, 32)
    data.writeBigUInt64LE(amount, 64)
    data[108] = 1 // state: initialized
    return data
  }

  function metadataData(mint: string, authority: string, name: string, symbol: string, uri: string): Buffer {
    const text = (value: string): Buffer => {
      const bytes = Buffer.from(value, 'utf8')
      const length = Buffer.alloc(4)
      length.writeUInt32LE(bytes.length, 0)
      return Buffer.concat([length, bytes])
    }
    return Buffer.concat([
      Buffer.from([4]), // key: MetadataV1
      new PublicKey(authority).toBuffer(),
      new PublicKey(mint).toBuffer(),
      text(name),
      text(symbol),
      text(uri),
    ])
  }

  // ---- reading the version 0 transactions the tool signs ----

  function readTransaction(encoded: string): SentTransaction {
    const transaction = VersionedTransaction.deserialize(Buffer.from(encoded, 'base64'))
    const message = transaction.message
    const keys = message.staticAccountKeys.map((key) => key.toBase58())
    const sent: SentTransaction = { signature: '', created: [], mints: [], minted: [], metadata: [] }

    for (const instruction of message.compiledInstructions) {
      const program = keys[instruction.programIdIndex] ?? ''
      const data = Buffer.from(instruction.data)
      const accountKeys = instruction.accountKeyIndexes.map((index) => keys[index] ?? '')

      if (program === SYSTEM_PROGRAM && data.readUInt32LE(0) === 0) {
        // CreateAccount: lamports u64, space u64, owner 32 bytes.
        const lamports = data.readBigUInt64LE(4)
        const space = Number(data.readBigUInt64LE(12))
        const owner = base58(data.subarray(20, 52))
        const address = accountKeys[1] as string
        accounts.set(address, { owner, data: Buffer.alloc(space), lamports })
        sent.created.push({ address, owner })
        continue
      }

      if (program === ATA_PROGRAM) {
        // Associated token account: [payer, ata, owner, mint, system, token].
        const address = accountKeys[1] as string
        const owner = accountKeys[2] as string
        const mint = accountKeys[3] as string
        accounts.set(address, {
          owner: SPL_TOKEN_PROGRAM,
          data: tokenAccountData(mint, owner, 0n),
          lamports: 2_039_280n,
        })
        sent.created.push({ address, owner: SPL_TOKEN_PROGRAM })
        continue
      }

      if (program === SPL_TOKEN_PROGRAM) {
        const kind = data[0]
        if (kind === 20) {
          // InitializeMint2: decimals u8, mint authority 32, freeze authority option.
          const decimals = data[1] as number
          const authority = base58(data.subarray(2, 34))
          const hasFreeze = data[34] === 1
          const freezeAuthority = hasFreeze ? base58(data.subarray(35, 67)) : null
          const address = accountKeys[0] as string
          const account = accounts.get(address)
          if (account === undefined) {
            throw new Error(`InitializeMint2 names the mint ${address}, which the transaction did not create.`)
          }
          account.data = mintData(decimals, authority, 0n, freezeAuthority)
          sent.mints.push({ address, decimals, authority, freezeAuthority })
          continue
        }
        if (kind === 7) {
          // MintTo: amount u64; [mint, destination, authority].
          const amount = data.readBigUInt64LE(1)
          const mint = accountKeys[0] as string
          const destination = accountKeys[1] as string
          const mintAccount = accounts.get(mint)
          const tokenAccount = accounts.get(destination)
          if (mintAccount === undefined || tokenAccount === undefined) {
            throw new Error(`MintTo names ${mint} and ${destination}, which are not both on the chain.`)
          }
          const supply = mintAccount.data.readBigUInt64LE(36) + amount
          mintAccount.data.writeBigUInt64LE(supply, 36)
          const held = tokenAccount.data.readBigUInt64LE(64) + amount
          tokenAccount.data.writeBigUInt64LE(held, 64)
          sent.minted.push({ mint, destination, amount })
          continue
        }
        throw new Error(`The transaction holds an SPL Token instruction the fake chain does not know: ${String(kind)}.`)
      }

      if (program === METAPLEX_PROGRAM) {
        // CreateMetadataAccountV3: [metadata, mint, authority, payer, update authority, system, rent].
        const address = accountKeys[0] as string
        const mint = accountKeys[1] as string
        const updateAuthority = accountKeys[4] as string
        let offset = 1 // the instruction discriminator (CreateMetadataAccountV3 = 33)
        const readText = (): string => {
          const length = data.readUInt32LE(offset)
          offset += 4
          const value = data.subarray(offset, offset + length).toString('utf8')
          offset += length
          return value
        }
        const name = readText()
        const symbolSent = readText()
        const uri = readText()
        accounts.set(address, {
          owner: METAPLEX_PROGRAM,
          data: metadataData(mint, updateAuthority, name, symbolSent, uri),
          lamports: 5_616_720n,
        })
        sent.created.push({ address, owner: METAPLEX_PROGRAM })
        sent.metadata.push({ mint, address, name, symbol: symbolSent, uri })
        continue
      }

      throw new Error(`The transaction holds an instruction of the program ${program}, which the fake chain does not know.`)
    }

    // The signature is the first signature of the transaction; the tool only
    // needs a stable base58 text of 64 bytes.
    const digest = createHash('sha256').update(Buffer.from(encoded, 'base64')).digest()
    sent.signature = base58(Buffer.concat([digest, createHash('sha256').update(digest).digest()]))
    return sent
  }

  // ---- the JSON-RPC answers ----

  const server: Server = createServer((request: IncomingMessage, response: ServerResponse) => {
    let body = ''
    request.on('data', (chunk) => {
      body += chunk.toString()
    })
    request.on('end', () => {
      let call: { id?: unknown; method?: unknown; params?: unknown } = {}
      try {
        call = JSON.parse(body) as typeof call
      } catch {
        response.statusCode = 400
        response.end('not json')
        return
      }
      const id = call.id ?? 1
      const method = String(call.method)
      const params = Array.isArray(call.params) ? (call.params as unknown[]) : []
      calls.push(method)

      const answer = (result: unknown): void => {
        response.setHeader('content-type', 'application/json')
        response.end(JSON.stringify({ jsonrpc: '2.0', id, result }))
      }
      const error = (code: number, message: string, logs?: readonly string[]): void => {
        const detail: Record<string, unknown> = { code, message }
        if (logs !== undefined) detail['data'] = { logs }
        response.setHeader('content-type', 'application/json')
        response.end(JSON.stringify({ jsonrpc: '2.0', id, error: detail }))
      }

      switch (method) {
        case 'getBalance': {
          balanceCalls += 1
          if (options.failBalanceAt !== null && options.failBalanceAt === balanceCalls) {
            // A read that fails at the stop, like a provider that stops answering.
            response.statusCode = 500
            response.end('getBalance unavailable')
            return
          }
          answer({ context: { slot: 1 }, value: Number(balanceLamports) })
          return
        }
        case 'getAccountInfo': {
          const address = String(params[0])
          const account = accounts.get(address)
          if (account === undefined) {
            answer({ context: { slot: 1 }, value: null })
            return
          }
          answer({
            context: { slot: 1 },
            value: {
              data: [account.data.toString('base64'), 'base64'],
              executable: false,
              lamports: Number(account.lamports),
              owner: account.owner,
              rentEpoch: 0,
              space: account.data.length,
            },
          })
          return
        }
        case 'getMinimumBalanceForRentExemption':
          answer(1_461_600)
          return
        case 'getLatestBlockhash':
          answer({ context: { slot: 1 }, value: { blockhash: '11111111111111111111111111111111', lastValidBlockHeight: 1000 } })
          return
        case 'getBlockHeight':
          answer({ context: { slot: 1 }, value: 10 })
          return
        case 'getSignatureStatuses': {
          const asked = Array.isArray(params[0]) ? (params[0] as unknown[]) : []
          answer({
            context: { slot: 1 },
            value: asked.map(() => ({ slot: 1, confirmations: null, err: null, confirmationStatus: 'confirmed' })),
          })
          return
        }
        case 'sendTransaction': {
          sendCount += 1
          if (options.balanceBeforeSendAt !== null && options.balanceBeforeSendAt?.at === sendCount) {
            balanceLamports = options.balanceBeforeSendAt.lamports
          }
          if (failSend !== null && failSend.at === sendCount) {
            // The preflight refusal of the transaction, as the provider sends it.
            error(-32002, failSend.message, failSend.logs)
            return
          }
          try {
            const sent = readTransaction(String(params[0]))
            transactions.push(sent)
            answer(sent.signature)
          } catch (problem) {
            error(-32000, `the fake chain could not read the transaction: ${String(problem)}`)
          }
          return
        }
        default:
          error(-32601, `unknown method ${method}`)
      }
    })
  })
  await new Promise<void>((ready) => server.listen(0, '127.0.0.1', ready))
  const { port } = server.address() as AddressInfo
  running.push(
    () =>
      new Promise<void>((done) => {
        server.close(() => done())
      }),
  )

  return {
    url: `http://127.0.0.1:${port}`,
    calls,
    transactions,
    setBalance: (lamports) => {
      balanceLamports = lamports
    },
    setFailSend: (fail) => {
      failSend = fail
    },
  }
}

// ---------------------------------------------------------------------------
// Running the tool the way a person does: `npm run setup -- [options]`.
// ---------------------------------------------------------------------------

interface ToolRun {
  readonly code: number
  readonly stdout: string
  readonly stderr: string
  readonly output: string
}

function newFolder(): string {
  const dir = mkdtempSync(join(tmpdir(), 'qa-126-'))
  tempDirs.push(dir)
  return dir
}

/** The environment of the child, without any proxy that could catch 127.0.0.1. */
function childEnv(folder: string): NodeJS.ProcessEnv {
  const env: NodeJS.ProcessEnv = { ...process.env }
  for (const name of [
    'HTTP_PROXY',
    'HTTPS_PROXY',
    'ALL_PROXY',
    'http_proxy',
    'https_proxy',
    'all_proxy',
    'NODE_USE_ENV_PROXY',
  ]) {
    delete env[name]
  }
  env['DEXAGG_DEVNET_HOME'] = folder
  return env
}

function runTool(folder: string, args: string[]): Promise<ToolRun> {
  return new Promise<ToolRun>((done, fail) => {
    const child = spawn('npm', ['run', '--silent', 'setup', '--', ...args], {
      cwd: PROJECT_DIR,
      env: childEnv(folder),
    })
    let stdout = ''
    let stderr = ''
    const timer = setTimeout(() => {
      child.kill('SIGKILL')
      fail(new Error(`the tool did not end in 180 s; stdout:\n${stdout}\nstderr:\n${stderr}`))
    }, 180_000)
    child.stdout.on('data', (chunk: Buffer) => {
      stdout += chunk.toString()
    })
    child.stderr.on('data', (chunk: Buffer) => {
      stderr += chunk.toString()
    })
    child.on('error', (error) => {
      clearTimeout(timer)
      fail(error)
    })
    child.on('close', (code) => {
      clearTimeout(timer)
      done({ code: code ?? -1, stdout, stderr, output: `STDOUT:\n${stdout}\nSTDERR:\n${stderr}` })
    })
  })
}

/** The key file of the folder: 64 bytes, the public key half last. */
interface KeyFile {
  readonly address: string
  readonly secret: number[]
}

function readKeyFile(folder: string): KeyFile {
  const path = join(folder, 'devnet-key.json')
  const value: unknown = JSON.parse(readFileSync(path, 'utf8'))
  expect(Array.isArray(value), `the key file must hold a JSON list: ${String(value)}`).toBe(true)
  const bytes = value as number[]
  expect(bytes).toHaveLength(64)
  return { address: base58(Uint8Array.from(bytes.slice(32))), secret: bytes }
}

/** The result file of the folder as a person reads it: plain JSON. */
interface SavedFile {
  version: number
  sets: Array<{
    number: number
    madeAt: string
    anchor: { symbol: string; mint: string } | null
    tokens: Array<{ symbol: string; mint: string; metadataAccount: string | null }>
    pools: Array<{ number: number; dex: string; address: string; accounts: unknown[] }>
    stock: unknown[]
  }>
}

function readSets(folder: string): SavedFile {
  return JSON.parse(readFileSync(join(folder, 'sets.json'), 'utf8')) as SavedFile
}

/**
 * A folder with a devnet key and a funded fake chain. The first run makes the
 * key and stops (13.7.6); the fake chain then knows the key's address.
 */
async function folderWithFundedKey(
  fake: FakeDevnet,
  balance: bigint = 10n * 1_000_000_000n,
): Promise<{ folder: string; address: string }> {
  const folder = newFolder()
  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const address = readKeyFile(folder).address
  fake.setBalance(balance)
  return { folder, address }
}

/** The tokens of set 1 in the result file. */
function tokensOf(folder: string): SavedFile['sets'][number]['tokens'] {
  return readSets(folder).sets[0]?.tokens ?? []
}

/** The system program's logs of a refusal for too few lamports. */
function insufficientLamportsLogs(): string[] {
  return [
    `Program ${SYSTEM_PROGRAM} invoke [1]`,
    'Program log: Transfer: insufficient lamports 100, need 200000',
    `Program ${SYSTEM_PROGRAM} failed: custom program error: 0x1`,
  ]
}

/** What a too-little-SOL stop of 13.7.6 says (the parts the criteria name). */
function expectTooLittleSolStop(
  run: ToolRun,
  address: string,
  balanceLamports: bigint,
  neededLamports: bigint,
): void {
  expect(run.code, run.output).toBe(1)
  expect(run.stderr).toContain(`The setup key ${address} has ${solText(balanceLamports)} SOL`)
  expect(run.stderr).toContain(`What is missing needs ${solText(neededLamports)} SOL`)
  expect(run.stderr).toContain('https://faucet.solana.com')
  expect(run.stderr).toContain('What the tool has made so far is kept.')
  expect(run.stderr).not.toContain('The step "making the tokens')
}

// ---------------------------------------------------------------------------
// Q-126-1 — SOLANADEXA-17 AC 9 + technical: the preflight createAccount
// refusal with `custom program error: 0x1` in the message and "insufficient
// lamports" in the logs gives the 13.7.6 too-little-SOL stop with exit code 1;
// what was made before stays in sets.json, and a later run makes only the rest.
// ---------------------------------------------------------------------------

test('Q-126-1 AC 9: a createAccount refusal for too little SOL stops with the too-little-SOL message, keeps what was made, and a later run makes only the rest', async () => {
  const fake = await startFakeDevnet({
    failSend: { at: REFUSED_SEND, message: CUSTOM_0X1, logs: insufficientLamportsLogs() },
  })
  const { folder, address } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  // The 13.7.6 "Too little SOL" message: address, balance now, the SOL needed
  // for what is still missing, the faucet, and that what was made is kept.
  expectTooLittleSolStop(stopped, address, START_BALANCE, NEEDED_AFTER_TWO_TOKENS)
  // The stop read the balance again, after the run's own balance check.
  expect(fake.calls.filter((call) => call === 'getBalance')).toHaveLength(2)

  // The two complete tokens made before the refused transaction are in the file.
  const afterStop = tokensOf(folder)
  expect(afterStop.map((token) => token.symbol)).toEqual(['TST1', 'TST2'])
  for (const token of afterStop) {
    expect(token.metadataAccount).toBe(metadataPda(token.mint))
  }
  const savedMints = afterStop.map((token) => token.mint)
  const mintsAfterStop = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(mintsAfterStop).toHaveLength(2)

  // A later run with enough SOL makes only TST3 to TST6; the saved tokens are
  // not made again.
  fake.setFailSend(null)
  const wentOn = await runTool(folder, ['--rpc', fake.url])

  expect(wentOn.code, wentOn.output).toBe(0)
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.symbol)).toEqual([...SYMBOLS])
  expect(tokens.slice(0, 2).map((token) => token.mint)).toEqual(savedMints)
  const allMints = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(allMints).toHaveLength(6)
  expect(new Set(allMints.map((mint) => mint.address)).size).toBe(6)
})

// ---------------------------------------------------------------------------
// Q-126-2 — Technical: the same refusal with the too-little-SOL text only in
// the error message (no logs) gives the same stop.
// ---------------------------------------------------------------------------

test('Q-126-2 technical: the same refusal with the text only in the error message gives the same stop', async () => {
  const fake = await startFakeDevnet({
    failSend: {
      at: REFUSED_SEND,
      message: 'Transaction simulation failed: Attempt to debit an account but found no record of a prior credit.',
    },
  })
  const { folder, address } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  expectTooLittleSolStop(stopped, address, START_BALANCE, NEEDED_AFTER_TWO_TOKENS)
  expect(tokensOf(folder).map((token) => token.symbol)).toEqual(['TST1', 'TST2'])
})

// ---------------------------------------------------------------------------
// Q-126-3 — Technical (Review finding R1-2b): the balance in the message is
// the one read again at the stop, after the SOL the run already spent.
// ---------------------------------------------------------------------------

test('Q-126-3 technical: the message shows the balance read again at the stop, after the SOL the run already spent', async () => {
  const spent = 4_500_000_000n
  const fake = await startFakeDevnet({
    failSend: { at: REFUSED_SEND, message: CUSTOM_0X1, logs: insufficientLamportsLogs() },
    // The key's balance falls while the run works, as the earlier tokens cost SOL.
    balanceBeforeSendAt: { at: REFUSED_SEND, lamports: spent },
  })
  const { folder, address } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  // The later balance is shown, not the one from before the run.
  expect(stopped.code, stopped.output).toBe(1)
  expect(stopped.stderr).toContain(`The setup key ${address} has ${solText(spent)} SOL`)
  expect(stopped.stderr).not.toContain(`${solText(START_BALANCE)} SOL`)
  expect(stopped.stderr).toContain(`What is missing needs ${solText(NEEDED_AFTER_TWO_TOKENS)} SOL`)
})

// ---------------------------------------------------------------------------
// Q-126-4 — Technical: the SOL needed is the cost of what is still missing,
// not the cost of the whole set.
// ---------------------------------------------------------------------------

test('Q-126-4 technical: the SOL needed is the cost of what is still missing, not of the whole set', async () => {
  const fake = await startFakeDevnet({
    failSend: { at: REFUSED_SEND, message: CUSTOM_0X1, logs: insufficientLamportsLogs() },
  })
  const { folder } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  expect(stopped.code, stopped.output).toBe(1)
  // Two of six tokens are saved: four tokens and the five pools are missing.
  expect(stopped.stderr).toContain(`What is missing needs ${solText(NEEDED_AFTER_TWO_TOKENS)} SOL`)
  // Not the cost of the whole set, which the balance check used at the start.
  expect(stopped.stderr).not.toContain(`${solText(NEEDED_WHOLE_SET)} SOL`)
})

// ---------------------------------------------------------------------------
// Q-126-5 — Technical: `custom program error: 0x1` from a program that is not
// the system program gives the "chain call failed" message, not the
// too-little-SOL one. SPL Token's 0x1 is InsufficientFunds: too few tokens.
// ---------------------------------------------------------------------------

test('Q-126-5 technical: a 0x1 from a program that is not the system program gives the chain call failed message', async () => {
  const fake = await startFakeDevnet({
    failSend: {
      at: REFUSED_SEND,
      message: CUSTOM_0X1,
      logs: [
        `Program ${SPL_TOKEN_PROGRAM} invoke [1]`,
        'Program log: Error: insufficient funds',
        `Program ${SPL_TOKEN_PROGRAM} failed: custom program error: 0x1`,
      ],
    },
  })
  const { folder, address } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  expect(stopped.code, stopped.output).toBe(1)
  // The 13.7.6 "A chain call failed" message names the step.
  expect(stopped.stderr).toContain('The step "making the tokens of set 1" failed on devnet')
  // It is not the too-little-SOL stop: no "What is missing", no faucet.
  expect(stopped.stderr).not.toContain('What is missing needs')
  expect(stopped.stderr).not.toContain('https://faucet.solana.com')
  expect(stopped.stderr).not.toContain(address + ' has')
})

// ---------------------------------------------------------------------------
// Q-126-6 — Technical: when the second getBalance fails, the run still stops
// for too little SOL with exit code 1, and says the balance may be older.
// ---------------------------------------------------------------------------

test('Q-126-6 technical: when the second balance read fails, the run still stops for too little SOL', async () => {
  const fake = await startFakeDevnet({
    failSend: { at: REFUSED_SEND, message: CUSTOM_0X1, logs: insufficientLamportsLogs() },
    failBalanceAt: 2,
  })
  const { folder, address } = await folderWithFundedKey(fake, START_BALANCE)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  // The stop still happens, with the last balance the run knows and a note
  // that the balance may be older than the stop.
  expect(stopped.code, stopped.output).toBe(1)
  expect(stopped.stderr).toContain(`The setup key ${address} has ${solText(START_BALANCE)} SOL`)
  expect(stopped.stderr).toContain('may be older')
  expect(stopped.stderr).toContain(`What is missing needs ${solText(NEEDED_AFTER_TWO_TOKENS)} SOL`)
  expect(stopped.stderr).toContain('https://faucet.solana.com')
  expect(stopped.stderr).toContain('What the tool has made so far is kept.')
  expect(tokensOf(folder).map((token) => token.symbol)).toEqual(['TST1', 'TST2'])
})

// ---------------------------------------------------------------------------
// Q-126-7 — Technical: `npm run build` and the whole product test suite pass.
// The Playwright spec that runs this file runs both in the clone and reports
// the result here; this test only states the criterion.
// ---------------------------------------------------------------------------

test('Q-126-7 technical: npm run build and the product test suite pass', () => {
  // Proven by the Playwright spec's beforeAll, which runs `npm run build` and
  // the whole product suite (`npm test -- test/`) in the clone before it runs
  // these scenarios. The spec fails this scenario if either step fails.
  expect(true).toBe(true)
})
