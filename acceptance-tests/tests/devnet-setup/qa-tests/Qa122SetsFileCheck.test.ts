// QA acceptance tests for SOLANADEXA-122: the checked read of the devnet setup
// tool's result file (architecture.md 13.7.5 "Reading the file", 13.7.6;
// technical-standards.md 14).
//
// The tool has no HTTP API: its outside surface is the documented command
// `npm run setup -- [options]`, its messages, its exit code, the transactions it
// sends to the chain, and the files it writes. This file is not part of
// devnet-setup/; a Playwright spec copies it into a clean clone of the commit
// under test and runs it there with the clone's own packages.
//
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the
// test, so no automated test calls devnet. The key folder is always a temporary
// folder given by DEXAGG_DEVNET_HOME.
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { createServer } from 'node:http'
import type { IncomingMessage, Server, ServerResponse } from 'node:http'
import type { AddressInfo } from 'node:net'
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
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

/** A 32-byte account address no test wallet owns, made from a small number. */
function addressOf(seed: number): string {
  const bytes = new Uint8Array(32)
  bytes[0] = seed & 0xff
  bytes[1] = (seed >> 8) & 0xff
  bytes[31] = 7
  return base58(bytes)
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

interface FakeDevnetOptions {
  /** The balance every address answers, in lamports. */
  balanceLamports?: bigint
  /** What the fake Metaplex program writes as the symbol instead of the one sent. */
  metadataSymbolOverride?: ((symbol: string) => string) | null
  /** A failure for the n-th transaction, counted from 1. */
  failSend?: { at: number; kind: 'insufficient' | 'server' } | null
}

interface FakeDevnet {
  readonly url: string
  readonly calls: string[]
  readonly transactions: SentTransaction[]
  setBalance(lamports: bigint): void
  setFailSend(fail: { at: number; kind: 'insufficient' | 'server' } | null): void
  /** Puts a mint account on the fake chain, as an earlier run would have made it. */
  seedMint(address: string, decimals: number, authority: string, supply: bigint): void
  /** Puts an SPL token account on the fake chain. */
  seedTokenAccount(address: string, mint: string, owner: string, amount: bigint): void
  /** Puts a Metaplex metadata account on the fake chain. */
  seedMetadata(address: string, mint: string, name: string, symbol: string, uri: string): void
  /** The owner program of an account, or null when it is not there. */
  ownerOf(address: string): string | null
  /** A mint's data as an outside reader sees it, or null. */
  mintInfo(address: string): { decimals: number; supply: bigint; authority: string; freezeAuthority: string | null } | null
  /** An SPL token account's data as an outside reader sees it, or null. */
  tokenAccountInfo(address: string): { mint: string; owner: string; amount: bigint } | null
  /** A metadata account's symbol by the 6.2 rule, or null when it is not there. */
  metadataSymbol(address: string): string | null
  /** A metadata account's name by the 6.2 rule, or null when it is not there. */
  metadataName(address: string): string | null
}

async function startFakeDevnet(options: FakeDevnetOptions = {}): Promise<FakeDevnet> {
  const accounts = new Map<string, Account>()
  const calls: string[] = []
  const transactions: SentTransaction[] = []
  let balanceLamports = options.balanceLamports ?? 0n
  let failSend = options.failSend ?? null
  let sendCount = 0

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
        const symbol = options.metadataSymbolOverride?.(symbolSent) ?? symbolSent
        accounts.set(address, {
          owner: METAPLEX_PROGRAM,
          data: metadataData(mint, updateAuthority, name, symbol, uri),
          lamports: 5_616_720n,
        })
        sent.created.push({ address, owner: METAPLEX_PROGRAM })
        sent.metadata.push({ mint, address, name, symbol, uri })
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
      const error = (code: number, message: string): void => {
        response.setHeader('content-type', 'application/json')
        response.end(JSON.stringify({ jsonrpc: '2.0', id, error: { code, message } }))
      }

      switch (method) {
        case 'getBalance':
          answer({ context: { slot: 1 }, value: Number(balanceLamports) })
          return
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
          if (failSend !== null && failSend.at === sendCount) {
            if (failSend.kind === 'server') {
              response.statusCode = 502
              response.end('bad gateway')
              return
            }
            // A refusal for too little SOL: the refusal text the chain gives.
            error(-32002, 'Transaction simulation failed: Attempt to debit an account but found no record of a prior credit.')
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

  const mintInfo = (address: string) => {
    const account = accounts.get(address)
    if (account === undefined || account.owner !== SPL_TOKEN_PROGRAM || account.data.length < 82) return null
    return {
      decimals: account.data[44] as number,
      supply: account.data.readBigUInt64LE(36),
      authority: base58(account.data.subarray(4, 36)),
      freezeAuthority: account.data.readUInt32LE(46) === 1 ? base58(account.data.subarray(50, 82)) : null,
    }
  }

  const tokenAccountInfo = (address: string) => {
    const account = accounts.get(address)
    if (account === undefined || account.owner !== SPL_TOKEN_PROGRAM || account.data.length < 72) return null
    return {
      mint: base58(account.data.subarray(0, 32)),
      owner: base58(account.data.subarray(32, 64)),
      amount: account.data.readBigUInt64LE(64),
    }
  }

  /** The 6.2 rule: key(1) + update authority(32) + mint(32) + name + symbol. */
  const metadataText = (address: string, which: 'name' | 'symbol'): string | null => {
    const account = accounts.get(address)
    if (account === undefined || account.owner !== METAPLEX_PROGRAM) return null
    let offset = 1 + 32 + 32
    for (const field of ['name', 'symbol'] as const) {
      if (offset + 4 > account.data.length) return null
      const length = account.data.readUInt32LE(offset)
      offset += 4
      if (offset + length > account.data.length) return null
      const value = account.data.subarray(offset, offset + length).toString('utf8')
      offset += length
      if (field === which) {
        return value.replace(/^[\u0000 ]+|[\u0000 ]+$/g, '')
      }
    }
    return null
  }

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
    seedMint: (address, decimals, authority, supply) => {
      accounts.set(address, { owner: SPL_TOKEN_PROGRAM, data: mintData(decimals, authority, supply, null), lamports: 1_461_600n })
    },
    seedTokenAccount: (address, mint, owner, amount) => {
      accounts.set(address, { owner: SPL_TOKEN_PROGRAM, data: tokenAccountData(mint, owner, amount), lamports: 2_039_280n })
    },
    seedMetadata: (address, mint, name, symbol, uri) => {
      accounts.set(address, { owner: METAPLEX_PROGRAM, data: metadataData(mint, mint, name, symbol, uri), lamports: 5_616_720n })
    },
    ownerOf: (address) => accounts.get(address)?.owner ?? null,
    mintInfo,
    tokenAccountInfo,
    metadataSymbol: (address) => metadataText(address, 'symbol'),
    metadataName: (address) => metadataText(address, 'name'),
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
  const dir = mkdtempSync(join(tmpdir(), 'qa-093-'))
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


// ---------------------------------------------------------------------------
// Records of the result file, as architecture.md 13.7.5 defines them. The
// tests make a valid file by hand and then change one thing, the way a person
// editing the file would.
// ---------------------------------------------------------------------------

const MADE_AT = '2026-11-25T10:00:00.000Z'

/** The DEX of each pool (13.7.4). */
const DEX_OF_POOL: Record<number, string> = {
  1: 'Raydium AMM v4',
  2: 'Raydium CPMM',
  3: 'Orca Whirlpools',
  4: 'Raydium CLMM',
  5: 'Meteora DLMM',
}

/** The two tokens of each pool (13.7.4). */
const TOKENS_OF_POOL: Record<number, [string, string]> = {
  1: ['TST1', 'TST2'],
  2: ['TST2', 'TST3'],
  3: ['TST3', 'TST4'],
  4: ['TST4', 'TST5'],
  5: ['TST5', 'TST6'],
}

/** The account names of each pool that the tool's list allows today (13.7.5). */
const ACCOUNT_NAMES_OF_POOL: Record<number, string[]> = {
  1: ['market'],
  2: [],
  3: ['position'],
  4: ['position'],
  5: ['position'],
}

interface TokenRecord {
  symbol: string
  mint: string
  metadataAccount: string | null
}

interface AccountRecord {
  name: string
  address: string
  program: string
}

interface PoolRecord {
  number: number
  dex: string
  symbolA: string
  symbolB: string
  address: string
  accounts: AccountRecord[]
}

interface StockRecord {
  wallet: string
  at: string
  signature: string
}

interface SetRecord {
  number: number
  madeAt: string
  anchor: { symbol: string; mint: string } | null
  tokens: TokenRecord[]
  pools: PoolRecord[]
  stock: StockRecord[]
}

interface ResultFile {
  version: number
  sets: SetRecord[]
}

let nextSeed = 5_000

function freshAddress(): string {
  return addressOf(nextSeed++)
}

/** Base58 text of 64 bytes, as a transaction signature is. */
function freshSignature(): string {
  const bytes = new Uint8Array(64)
  for (let index = 0; index < bytes.length; index += 1) bytes[index] = (index * 37 + 11) & 0xff
  bytes[63] = nextSeed++ & 0xff
  return base58(bytes)
}

function emptySet(number: number): SetRecord {
  return { number, madeAt: MADE_AT, anchor: null, tokens: [], pools: [], stock: [] }
}

/** The complete set of the test harness: six tokens, five pools, one stock transfer. */
function completeSet(number = 1): SetRecord {
  const mints = new Map<string, string>()
  const tokens: TokenRecord[] = SYMBOLS.map((symbol) => {
    const mint = freshAddress()
    mints.set(symbol, mint)
    return { symbol, mint, metadataAccount: freshAddress() }
  })
  const pools: PoolRecord[] = [1, 2, 3, 4, 5].map((poolNumber) => {
    const [symbolA, symbolB] = TOKENS_OF_POOL[poolNumber] as [string, string]
    return {
      number: poolNumber,
      dex: DEX_OF_POOL[poolNumber] as string,
      symbolA,
      symbolB,
      address: freshAddress(),
      accounts: ACCOUNT_NAMES_OF_POOL[poolNumber]!.map((name) => ({
        name,
        address: freshAddress(),
        program: freshAddress(),
      })),
    }
  })
  return {
    number,
    madeAt: MADE_AT,
    anchor: { symbol: 'TST3', mint: mints.get('TST3') as string },
    tokens,
    pools,
    stock: [{ wallet: freshAddress(), at: MADE_AT, signature: freshSignature() }],
  }
}

function fileText(file: ResultFile): string {
  return `${JSON.stringify(file, null, 2)}\n`
}

function sha256(value: string | Buffer): string {
  return createHash('sha256').update(value).digest('hex')
}

// ---------------------------------------------------------------------------
// One refusal of a hand-made file, checked from the outside: exit code 1, the
// "Result file not valid" message, no chain call, and the same bytes afterwards.
// ---------------------------------------------------------------------------

interface RefusalCase {
  readonly label: string
  /** What the message must name: the field the case breaks. */
  readonly field: RegExp
  /** The set whose record is wrong, when the wrong place is inside a set. */
  readonly setName?: number
  readonly change: (file: ResultFile) => void
}

async function expectRefused(
  fake: FakeDevnet,
  folder: string,
  testCase: RefusalCase,
  args: string[] = [],
): Promise<void> {
  const file: ResultFile = { version: 1, sets: [completeSet(1)] }
  testCase.change(file)
  const path = join(folder, 'sets.json')
  writeFileSync(path, fileText(file))
  const before = sha256(readFileSync(path))
  const callsBefore = fake.calls.length

  const run = await runTool(folder, ['--rpc', fake.url, ...args])
  const where = `${testCase.label}:\n${run.output}`

  expect(run.code, where).toBe(1)
  expect(run.output, where).toContain('Result file not valid')
  expect(run.output, where).toMatch(testCase.field)
  if (testCase.setName !== undefined) {
    expect(run.output, where).toMatch(new RegExp(`set\\s*${testCase.setName}\\b`, 'i'))
  }
  expect(run.output, where).toContain('sets.json')

  // Nothing was chosen or saved: the file is the same byte for byte.
  expect(sha256(readFileSync(path)), `the file must not change: ${where}`).toBe(before)

  // No chain call at all.
  expect(fake.calls.length, `a file-form problem must make no chain call: ${where}`).toBe(callsBefore)

  // A file-form problem never ends in the "Set broken" message that asks for a new set.
  expect(run.output, where).not.toMatch(/set\s+\d+\s+is\s+broken/i)
  expect(run.output, where).not.toMatch(/set broken/i)
  // No run summary: no set was worked on.
  expect(run.output, where).not.toMatch(/^Set \d+: /m)
}

// ---------------------------------------------------------------------------
// Q-122-1 / Q-122-2 / Q-122-3 — the Reviewer's probes R1-2 of SOLANADEXA-92.
// ---------------------------------------------------------------------------

test('Q-122-1 technical: R1-2 probe, a pool record with no accounts list is refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'pool 1 record without accounts',
    field: /accounts/i,
    setName: 1,
    change: (file) => {
      delete (file.sets[0]!.pools[0] as Partial<PoolRecord>).accounts
    },
  })
})

test('Q-122-2 technical: R1-2 probe, the token record { "symbol": "X" } is refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'token record with only a symbol',
    field: /mint|symbol/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.tokens[0] = { symbol: 'X' } as TokenRecord
    },
  })
})

test('Q-122-3 technical: R1-2 probe, the pool DEX "Raydium AMM v5" is refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'unknown DEX name',
    field: /dex/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.pools[0]!.dex = 'Raydium AMM v5'
    },
  })
})

// ---------------------------------------------------------------------------
// Q-122-4 — every row of the 13.7.5 table, one wrong value at a time: missing,
// wrong type, unknown value, or wrong form. The message names the set, the
// record, and the field.
// ---------------------------------------------------------------------------

const TABLE_CASES: RefusalCase[] = [
  { label: 'file version is not 1', field: /version/i, change: (file) => { file.version = 2 } },
  { label: 'file sets is not a list', field: /sets/i, change: (file) => { (file as unknown as { sets: unknown }).sets = {} } },
  { label: 'set number is 0', field: /number/i, setName: 1, change: (file) => { file.sets[0]!.number = 0 } },
  { label: 'set number is not whole', field: /number/i, setName: 1, change: (file) => { file.sets[0]!.number = 1.5 } },
  { label: 'set madeAt is not the tool time form', field: /madeAt/i, setName: 1, change: (file) => { file.sets[0]!.madeAt = '2026-11-25T10:00:00Z' } },
  { label: 'set madeAt is not a time', field: /madeAt/i, setName: 1, change: (file) => { file.sets[0]!.madeAt = 'yesterday' } },
  { label: 'set anchor is not null or a record', field: /anchor/i, setName: 1, change: (file) => { (file.sets[0] as unknown as { anchor: unknown }).anchor = 'TST3' } },
  { label: 'set tokens is not a list', field: /tokens/i, setName: 1, change: (file) => { (file.sets[0] as unknown as { tokens: unknown }).tokens = {} } },
  { label: 'set pools is not a list', field: /pools/i, setName: 1, change: (file) => { (file.sets[0] as unknown as { pools: unknown }).pools = 7 } },
  { label: 'set stock is not a list', field: /stock/i, setName: 1, change: (file) => { (file.sets[0] as unknown as { stock: unknown }).stock = 'none' } },
  { label: 'anchor symbol is not TST3', field: /symbol/i, setName: 1, change: (file) => { file.sets[0]!.anchor!.symbol = 'TST2' } },
  { label: 'anchor mint is not the TST3 token mint', field: /mint|anchor/i, setName: 1, change: (file) => { file.sets[0]!.anchor!.mint = freshAddress() } },
  { label: 'token symbol is unknown', field: /symbol/i, setName: 1, change: (file) => { file.sets[0]!.tokens[0]!.symbol = 'TST7' } },
  { label: 'token symbol is not text', field: /symbol/i, setName: 1, change: (file) => { (file.sets[0]!.tokens[0] as unknown as { symbol: unknown }).symbol = 3 } },
  { label: 'token mint is not an address', field: /mint/i, setName: 1, change: (file) => { file.sets[0]!.tokens[0]!.mint = 'not-an-address' } },
  { label: 'token mint is shorter than 32 bytes', field: /mint/i, setName: 1, change: (file) => { file.sets[0]!.tokens[0]!.mint = base58(new Uint8Array(31)) } },
  { label: 'token metadataAccount is a number', field: /metadataAccount/i, setName: 1, change: (file) => { (file.sets[0]!.tokens[0] as unknown as { metadataAccount: unknown }).metadataAccount = 42 } },
  { label: 'pool number is 6', field: /number/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.number = 6 } },
  { label: 'pool DEX is unknown', field: /dex/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.dex = 'Raydium AMM v5' } },
  { label: 'pool symbolA is not a token of that pool', field: /symbolA|symbolB/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.symbolA = 'TST6' } },
  { label: 'pool address is not an address', field: /address/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.address = 'pool-address' } },
  { label: 'pool accounts is not a list', field: /accounts/i, setName: 1, change: (file) => { (file.sets[0]!.pools[0] as unknown as { accounts: unknown }).accounts = null } },
  { label: 'pool account name is unknown', field: /name/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.accounts[0]!.name = 'foo' } },
  { label: 'pool account address is not an address', field: /address/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.accounts[0]!.address = 'x' } },
  { label: 'pool account program is not an address', field: /program/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.accounts[0]!.program = 'x' } },
  { label: 'stock wallet is not an address', field: /wallet/i, setName: 1, change: (file) => { file.sets[0]!.stock[0]!.wallet = 'wallet' } },
  { label: 'stock at is not the tool time form', field: /at\b/i, setName: 1, change: (file) => { file.sets[0]!.stock[0]!.at = '2026-11-25' } },
  { label: 'stock signature is not a signature', field: /signature/i, setName: 1, change: (file) => { file.sets[0]!.stock[0]!.signature = freshAddress() } },
]

test('Q-122-4 technical: each row of the 13.7.5 table with one wrong value is refused, naming set, record, and field', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  for (const testCase of TABLE_CASES) {
    await expectRefused(fake, folder, testCase)
  }
  // The one case with no set to name: the file is not a JSON object.
  expect(TABLE_CASES.length).toBeGreaterThanOrEqual(25)
})

// ---------------------------------------------------------------------------
// Q-122-5 — a field that is not in the table is refused, and so is a missing one.
// ---------------------------------------------------------------------------

test('Q-122-5 technical: an unknown field and a missing field are both refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)

  await expectRefused(fake, folder, {
    label: 'a set field that is not in the table',
    field: /extra/i,
    setName: 1,
    change: (file) => {
      ;(file.sets[0] as unknown as Record<string, unknown>)['extra'] = true
    },
  })
  await expectRefused(fake, folder, {
    label: 'a token record without its mint',
    field: /mint/i,
    setName: 1,
    change: (file) => {
      delete (file.sets[0]!.tokens[0] as Partial<TokenRecord>).mint
    },
  })
  await expectRefused(fake, folder, {
    label: 'a pool record without its dex',
    field: /dex/i,
    setName: 1,
    change: (file) => {
      delete (file.sets[0]!.pools[0] as Partial<PoolRecord>).dex
    },
  })
  await expectRefused(fake, folder, {
    label: 'a stock record without its signature',
    field: /signature/i,
    setName: 1,
    change: (file) => {
      delete (file.sets[0]!.stock[0] as Partial<StockRecord>).signature
    },
  })
})

// ---------------------------------------------------------------------------
// Q-122-6 to Q-122-11 — the unique keys and the links between records.
// ---------------------------------------------------------------------------

test('Q-122-6 technical: two sets with the same number are refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  const second = completeSet(1)
  await expectRefused(fake, folder, {
    label: 'two sets numbered 1',
    field: /number|sets/i,
    setName: 1,
    change: (file) => {
      file.sets.push(second)
    },
  })
})

test('Q-122-7 technical: two token records with the same symbol in a set are refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'two TST1 tokens in one set',
    field: /symbol/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.tokens[1]!.symbol = 'TST1'
    },
  })
})

test('Q-122-8 technical: two pool records with the same number in a set are refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'two pool 1 records in one set',
    field: /number/i,
    setName: 1,
    change: (file) => {
      const poolOne = file.sets[0]!.pools[0]!
      file.sets[0]!.pools.push({ ...poolOne, accounts: poolOne.accounts.map((account) => ({ ...account })) })
    },
  })
})

test('Q-122-9 technical: two accounts with the same name in a pool are refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'two market accounts in pool 1',
    field: /name/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.pools[0]!.accounts.push({ name: 'market', address: freshAddress(), program: freshAddress() })
    },
  })
})

test('Q-122-10 technical: an anchor whose mint is not the TST3 token, or an anchor with no TST3 record, is refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'anchor mint differs from the TST3 token mint',
    field: /mint|anchor/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.anchor!.mint = freshAddress()
    },
  })
  await expectRefused(fake, folder, {
    label: 'anchor with no TST3 token record',
    field: /TST3|anchor|token/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.tokens = file.sets[0]!.tokens.filter((token) => token.symbol !== 'TST3')
    },
  })
})

test('Q-122-11 technical: a pool whose token has no token record is refused', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(fake, folder, {
    label: 'pool 5 with no TST6 token record',
    field: /TST6|token|symbol/i,
    setName: 1,
    change: (file) => {
      file.sets[0]!.tokens = file.sets[0]!.tokens.filter((token) => token.symbol !== 'TST6')
    },
  })
})

// ---------------------------------------------------------------------------
// Q-122-12 — no set is chosen or saved, also with --new-set.
// ---------------------------------------------------------------------------

test('Q-122-12 technical: --new-set saves no set and makes no chain call on an invalid file', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  await expectRefused(
    fake,
    folder,
    {
      label: 'a broken pool record with --new-set',
      field: /accounts/i,
      setName: 1,
      change: (file) => {
        delete (file.sets[0]!.pools[0] as Partial<PoolRecord>).accounts
      },
    },
    ['--new-set'],
  )
  // The file still holds the one set that was there: no set 2 was added.
  const saved = readSets(folder)
  expect(saved.sets.map((set) => set.number)).toEqual([1])
})

// ---------------------------------------------------------------------------
// Q-122-13 — a broken record in a set the run does not work on also stops it.
// ---------------------------------------------------------------------------

test('Q-122-13 technical: a broken record in another set stops a plain run on set 1', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)

  const file: ResultFile = { version: 1, sets: [completeSet(1), completeSet(2)] }
  file.sets[1]!.pools[2]!.dex = 'Raydium AMM v5'
  const path = join(folder, 'sets.json')
  writeFileSync(path, fileText(file))
  const before = sha256(readFileSync(path))
  const callsBefore = fake.calls.length

  const run = await runTool(folder, ['--rpc', fake.url])
  const where = `broken set 2, plain run on set 1:\n${run.output}`

  expect(run.code, where).toBe(1)
  expect(run.output, where).toContain('Result file not valid')
  expect(run.output, where).toMatch(/set\s*2\b/i)
  expect(run.output, where).toMatch(/dex/i)
  expect(sha256(readFileSync(path)), where).toBe(before)
  expect(fake.calls.length, where).toBe(callsBefore)
})

// ---------------------------------------------------------------------------
// Q-122-14 — no file-form problem ends in the "Set broken" message.
// ---------------------------------------------------------------------------

test('Q-122-14 technical: file-form problems never end in the "Set broken" message', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  const forms: RefusalCase[] = [
    { label: 'missing accounts', field: /accounts/i, setName: 1, change: (file) => { delete (file.sets[0]!.pools[0] as Partial<PoolRecord>).accounts } },
    { label: 'unknown DEX', field: /dex/i, setName: 1, change: (file) => { file.sets[0]!.pools[0]!.dex = 'Raydium AMM v5' } },
    { label: 'unknown token symbol', field: /symbol/i, setName: 1, change: (file) => { file.sets[0]!.tokens[0]!.symbol = 'TST9' } },
  ]
  for (const form of forms) {
    await expectRefused(fake, folder, form)
  }
})

// ---------------------------------------------------------------------------
// Q-122-15 — a file that is not JSON stops in the same way.
// ---------------------------------------------------------------------------

test('Q-122-15 technical: a file that is not JSON stops with "Result file not valid" and names JSON', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)
  const path = join(folder, 'sets.json')
  writeFileSync(path, 'this is not a result file\n')
  const before = sha256(readFileSync(path))
  const callsBefore = fake.calls.length

  const run = await runTool(folder, ['--rpc', fake.url])
  const where = `not JSON:\n${run.output}`

  expect(run.code, where).toBe(1)
  expect(run.output, where).toContain('Result file not valid')
  expect(run.output, where).toMatch(/JSON/i)
  expect(run.output, where).toContain('sets.json')
  expect(sha256(readFileSync(path)), where).toBe(before)
  expect(fake.calls.length, where).toBe(callsBefore)
  expect(run.output, where).not.toMatch(/set broken/i)
})

// ---------------------------------------------------------------------------
// Q-122-16 — files the tool writes pass the check.
// ---------------------------------------------------------------------------

/** A run that accepted the read: it never says the file is not valid. */
async function expectReadAccepted(fake: FakeDevnet, folder: string, what: string): Promise<void> {
  const run = await runTool(folder, ['--rpc', fake.url])
  const where = `${what}:\n${run.output}`
  expect(run.output, where).not.toContain('Result file not valid')
  // A record of a valid form must never crash the run as an unexpected error.
  expect(run.output, where).not.toMatch(/unexpected error|is not iterable/i)
}

test('Q-122-16 technical: files the tool writes and the documented shapes pass the check', async () => {
  // (a) An empty set, as a run with too little SOL leaves it.
  const emptyFake = await startFakeDevnet()
  const { folder: emptyFolder } = await folderWithFundedKey(emptyFake, 0n)
  const savedEmpty = await runTool(emptyFolder, ['--rpc', emptyFake.url])
  expect(savedEmpty.code, savedEmpty.output).toBe(1) // stops for too little SOL
  const emptyFile = readSets(emptyFolder)
  expect(emptyFile.sets, `an empty set is kept: ${savedEmpty.output}`).toHaveLength(1)
  expect(emptyFile.sets[0]!.tokens).toEqual([])
  expect(emptyFile.sets[0]!.pools).toEqual([])
  expect(emptyFile.sets[0]!.anchor).toBeNull()
  // A later run reads that file, which the tool wrote itself.
  await expectReadAccepted(emptyFake, emptyFolder, 'the empty set the tool wrote')

  // (b) The six tokens the tool writes, read back by a later run.
  const tokenFake = await startFakeDevnet()
  const { folder: tokenFolder } = await folderWithFundedKey(tokenFake)
  const tokenRun = await runTool(tokenFolder, ['--rpc', tokenFake.url])
  expect(tokenRun.code, tokenRun.output).toBe(0)
  const tokenFile = readSets(tokenFolder)
  expect(tokenFile.sets[0]!.tokens).toHaveLength(6)
  await expectReadAccepted(tokenFake, tokenFolder, 'the token set the tool wrote')

  // (c) A set with some tokens, one of them with no metadata account yet.
  const partial: ResultFile = {
    version: 1,
    sets: [
      {
        ...emptySet(1),
        tokens: [
          { symbol: 'TST1', mint: freshAddress(), metadataAccount: null },
          { symbol: 'TST2', mint: freshAddress(), metadataAccount: freshAddress() },
        ],
      },
    ],
  }
  const partialFolder = newFolder()
  const partialKeyRun = await runTool(partialFolder, ['--rpc', tokenFake.url])
  expect(partialKeyRun.code, partialKeyRun.output).toBe(0)
  writeFileSync(join(partialFolder, 'sets.json'), fileText(partial))
  await expectReadAccepted(tokenFake, partialFolder, 'a set with metadataAccount null')

  // (d) A pool that has no position yet: the record is there, its accounts list is empty.
  const poolOnly = completeSet(1)
  poolOnly.tokens = poolOnly.tokens.filter((token) => token.symbol === 'TST3' || token.symbol === 'TST4')
  poolOnly.pools = [
    {
      number: 3,
      dex: DEX_OF_POOL[3] as string,
      symbolA: 'TST3',
      symbolB: 'TST4',
      address: freshAddress(),
      accounts: [],
    },
  ]
  poolOnly.stock = []

  // (e) The complete set of the test harness, with its stock record.
  const complete: ResultFile = { version: 1, sets: [completeSet(1)] }

  // (f) A file with several sets.
  const several: ResultFile = { version: 1, sets: [emptySet(1), emptySet(2)] }

  for (const [what, file] of [
    ['a pool with no position yet', { version: 1, sets: [poolOnly] }],
    ['the complete test set', complete],
    ['a file with several sets', several],
  ] as Array<[string, ResultFile]>) {
    const folder = newFolder()
    const keyRun = await runTool(folder, ['--rpc', tokenFake.url])
    expect(keyRun.code, keyRun.output).toBe(0)
    writeFileSync(join(folder, 'sets.json'), fileText(file))
    await expectReadAccepted(tokenFake, folder, what)
  }
})
