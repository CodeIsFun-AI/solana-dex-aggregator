// QA acceptance tests for SOLANADEXA-93: the devnet setup tool's token step
// (architecture.md 13.7.4, 13.7.5, 6.2; technical-standards.md 14).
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
// The key folder is always a temporary folder given by DEXAGG_DEVNET_HOME.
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
// Q-093-1 — SOLANADEXA-17 AC 6 (token part): a real run makes the six test
// tokens: 6 decimals, the key as mint authority, no freeze authority, and
// 1,000,000,000 of each in the key's token account. Every address is saved.
// ---------------------------------------------------------------------------

test('Q-093-1 SOLANADEXA-17 AC 6: a run makes the six test tokens with 6 decimals, the key as authority, and the full supply', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const run = await runTool(folder, ['--rpc', fake.url])
  expect(run.code, run.output).toBe(0)

  // Six mints, each made by its own transaction: 6 decimals, the key as mint
  // authority, no freeze authority.
  expect(fake.transactions).toHaveLength(18) // 6 × (mint, metadata, supply)
  const made = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(made).toHaveLength(6)
  for (const mint of made) {
    expect(mint.decimals).toBe(DECIMALS)
    expect(mint.authority).toBe(address)
    expect(mint.freezeAuthority).toBeNull()
    const onChain = fake.mintInfo(mint.address)
    expect(onChain?.decimals).toBe(DECIMALS)
    expect(onChain?.authority).toBe(address)
    expect(onChain?.freezeAuthority).toBeNull()
    expect(onChain?.supply).toBe(SUPPLY)

    // The full supply is in the key's token account.
    const tokenAccount = tokenAccountOf(mint.address, address)
    const held = fake.tokenAccountInfo(tokenAccount)
    expect(held?.mint).toBe(mint.address)
    expect(held?.owner).toBe(address)
    expect(held?.amount).toBe(SUPPLY)
  }

  // The supplies minted are the whole supply, in 6-decimal base units.
  const minted = fake.transactions.flatMap((transaction) => transaction.minted)
  expect(minted).toHaveLength(6)
  expect(minted.map((entry) => entry.amount)).toEqual([SUPPLY, SUPPLY, SUPPLY, SUPPLY, SUPPLY, SUPPLY])

  // The result file holds the six tokens in order, each with its two addresses.
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.symbol)).toEqual([...SYMBOLS])
  for (const [index, token] of tokens.entries()) {
    expect(token.mint).toBe(made[index]?.address)
    expect(token.metadataAccount).toBe(metadataPda(token.mint))
  }
  expect(run.stdout).toContain('Set 1: 6 of 6 tokens')
})

// ---------------------------------------------------------------------------
// Q-093-2 — SOLANADEXA-17 AC 11 (symbols): each metadata account is made at
// the Metaplex address of its mint, carries `DEXAGG Test Token N` and `TSTN`,
// and decodes with the 6.2 rule to its symbol.
// ---------------------------------------------------------------------------

test('Q-093-2 SOLANADEXA-17 AC 11: each metadata account is at the Metaplex address of its mint and decodes by the 6.2 rule to its symbol', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)

  const run = await runTool(folder, ['--rpc', fake.url])
  expect(run.code, run.output).toBe(0)

  const metadata = fake.transactions.flatMap((transaction) => transaction.metadata)
  expect(metadata).toHaveLength(6)

  for (const [index, entry] of metadata.entries()) {
    const symbol = SYMBOLS[index] as string
    // The account is at the Metaplex address of the mint (6.2).
    expect(entry.address).toBe(metadataPda(entry.mint))
    // The instruction carries the name, symbol, and empty URI of 13.7.4.
    expect(entry.name).toBe(`DEXAGG Test Token ${index + 1}`)
    expect(entry.symbol).toBe(symbol)
    expect(entry.uri).toBe('')
    // The account the program keeps decodes by 6.2 to the symbol, with the name.
    expect(fake.ownerOf(entry.address)).toBe(METAPLEX_PROGRAM)
    expect(fake.metadataSymbol(entry.address)).toBe(symbol)
    expect(fake.metadataName(entry.address)).toBe(`DEXAGG Test Token ${index + 1}`)
  }

  // The run completed, so the tool read each new metadata account back with the
  // 6.2 rule and found its symbol; a mismatch stops the run (see Q-093-3).
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.metadataAccount)).toEqual(metadata.map((entry) => entry.address))
  expect(run.stdout).toContain('6 of 6 tokens')
})

// ---------------------------------------------------------------------------
// Q-093-3 — SOLANADEXA-17 AC 11 / PD-13: when a new metadata account does not
// read back with its symbol, the run stops and makes no further tokens. It
// never makes tokens without symbols on its own.
// ---------------------------------------------------------------------------

test('Q-093-3 SOLANADEXA-17 AC 11 / PD-13: a metadata account that reads back a wrong symbol stops the run before more tokens are made', async () => {
  // The fake Metaplex program keeps a symbol other than the one the tool sent.
  const fake = await startFakeDevnet({ metadataSymbolOverride: (symbol) => `${symbol}X` })
  const { folder } = await folderWithFundedKey(fake)

  const run = await runTool(folder, ['--rpc', fake.url])

  expect(run.code, run.output).toBe(1)
  // The run says which account does not give the symbol, and why it stops.
  expect(run.stderr).toContain('symbol')
  expect(run.stderr).toContain('PD-13')
  // Only the mint of TST1 was made: no token without a symbol, and no TST2.
  const made = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(made).toHaveLength(1)
  expect(fake.transactions.filter((transaction) => transaction.metadata.length > 0)).toHaveLength(1)

  // The mint made before the stop is saved, without a metadata account.
  const tokens = tokensOf(folder)
  expect(tokens).toHaveLength(1)
  expect(tokens[0]?.symbol).toBe('TST1')
  expect(tokens[0]?.mint).toBe(made[0]?.address)
  expect(tokens[0]?.metadataAccount).toBeNull()
})

// ---------------------------------------------------------------------------
// Q-093-4 — SOLANADEXA-17 AC 7: a second run makes nothing new, changes no
// token, and leaves the result file as it was.
// ---------------------------------------------------------------------------

test('Q-093-4 SOLANADEXA-17 AC 7: a second run makes nothing new and changes no token', async () => {
  const fake = await startFakeDevnet()
  const { folder } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const fileBefore = readFileSync(join(folder, 'sets.json'), 'utf8')
  const transactionsBefore = fake.transactions.length
  const suppliesBefore = tokensOf(folder).map((token) => fake.mintInfo(token.mint)?.supply)

  const second = await runTool(folder, ['--rpc', fake.url])

  expect(second.code, second.output).toBe(0)
  // No transaction was sent, so no token, metadata account, or supply changed.
  expect(fake.transactions).toHaveLength(transactionsBefore)
  expect(readFileSync(join(folder, 'sets.json'), 'utf8')).toBe(fileBefore)
  expect(tokensOf(folder).map((token) => fake.mintInfo(token.mint)?.supply)).toEqual(suppliesBefore)
  expect(tokensOf(folder)).toHaveLength(6)
})

// ---------------------------------------------------------------------------
// Q-093-5 — SOLANADEXA-17 AC 9: a run that stops for too little SOL after some
// tokens keeps them saved, and a later run makes only the rest.
// ---------------------------------------------------------------------------

test('Q-093-5 SOLANADEXA-17 AC 9: a stop for too little SOL keeps the tokens made, and a later run makes only the rest', async () => {
  // The third token's first transaction is refused for too little SOL.
  const fake = await startFakeDevnet({ failSend: { at: 7, kind: 'insufficient' } })
  const { folder, address } = await folderWithFundedKey(fake)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  expect(stopped.code, stopped.output).toBe(1)
  // The message of 13.7.6: the public address, the SOL needed for what is
  // missing, and the faucet; and that what was made is kept. (The balance the
  // message shows at a stop in the middle is Review follow-up R1-2b,
  // SOLANADEXA-126, so it is not checked here.)
  expect(stopped.stderr).toContain(address)
  expect(stopped.stderr).toContain('1.440000000 SOL')
  expect(stopped.stderr).toContain('https://faucet.solana.com')
  expect(stopped.stderr).toContain('kept')

  // The first two tokens are saved whole and on the chain; nothing of the third.
  const afterStop = tokensOf(folder)
  expect(afterStop.map((token) => token.symbol)).toEqual(['TST1', 'TST2'])
  for (const token of afterStop) {
    expect(token.metadataAccount).not.toBeNull()
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
  const mintsAfterStop = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(mintsAfterStop).toHaveLength(2)
  const savedMints = afterStop.map((token) => token.mint)

  // The next run with enough SOL makes only TST3 to TST6.
  fake.setFailSend(null)
  const wentOn = await runTool(folder, ['--rpc', fake.url])

  expect(wentOn.code, wentOn.output).toBe(0)
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.symbol)).toEqual([...SYMBOLS])
  expect(tokens.slice(0, 2).map((token) => token.mint)).toEqual(savedMints)
  // The two saved tokens were not made again.
  const allMints = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(allMints).toHaveLength(6)
  expect(new Set(allMints.map((mint) => mint.address)).size).toBe(6)
  for (const token of tokens) {
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
})

// ---------------------------------------------------------------------------
// Q-093-6 — SOLANADEXA-17 AC 9 / AC 7: a stop between a mint and its metadata
// keeps the mint; the next run reuses that mint and makes only the rest.
// ---------------------------------------------------------------------------

test('Q-093-6 SOLANADEXA-17 AC 9: a stop between a mint and its metadata keeps the mint, and the next run reuses it', async () => {
  // The second transaction (the metadata of TST1) fails at the chain.
  const fake = await startFakeDevnet({ failSend: { at: 2, kind: 'server' } })
  const { folder, address } = await folderWithFundedKey(fake)

  const stopped = await runTool(folder, ['--rpc', fake.url])

  expect(stopped.code, stopped.output).toBe(1)
  // The failed-step message of 13.7.6 names the step and says how to go on.
  expect(stopped.stderr).toContain('making the tokens of set 1')
  expect(stopped.stderr).toContain('goes on from there')

  // The mint of TST1 was saved after it was made; its metadata was not.
  const afterStop = tokensOf(folder)
  expect(afterStop).toHaveLength(1)
  const firstMint = afterStop[0]?.mint as string
  expect(afterStop[0]?.symbol).toBe('TST1')
  expect(afterStop[0]?.metadataAccount).toBeNull()
  expect(fake.mintInfo(firstMint)?.decimals).toBe(DECIMALS)

  // The next run makes the metadata and supply of the same mint, then the rest.
  fake.setFailSend(null)
  const wentOn = await runTool(folder, ['--rpc', fake.url])

  expect(wentOn.code, wentOn.output).toBe(0)
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.symbol)).toEqual([...SYMBOLS])
  expect(tokens[0]?.mint).toBe(firstMint)
  expect(tokens[0]?.metadataAccount).toBe(metadataPda(firstMint))
  // No second mint for TST1: six mints for six tokens.
  const allMints = fake.transactions.flatMap((transaction) => transaction.mints)
  expect(allMints).toHaveLength(6)
  expect(allMints.filter((mint) => mint.address === firstMint)).toHaveLength(1)
  expect(fake.mintInfo(firstMint)?.supply).toBe(SUPPLY)
  expect(fake.tokenAccountInfo(tokenAccountOf(firstMint, address))?.amount).toBe(SUPPLY)
})

// ---------------------------------------------------------------------------
// Q-093-7 — Technical: token amounts are whole base units with no rounding
// (the `bigint` rule of technical-standards.md 14). An existing token account
// with 999,999,999,999,999 base units gets exactly 1 more.
// ---------------------------------------------------------------------------

test('Q-093-7 technical: the supply step mints exactly the missing base units, with no rounding', async () => {
  const fake = await startFakeDevnet()
  const folder = newFolder()

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const address = readKeyFile(folder).address
  fake.setBalance(10n * 1_000_000_000n)

  // A set whose TST1 already has its mint, its metadata, and almost the whole
  // supply: 999,999,999,999,999 of 1,000,000,000,000,000 base units.
  const mint = addressOf(41)
  const metadataAccount = metadataPda(mint)
  const almost = SUPPLY - 1n
  fake.seedMint(mint, DECIMALS, address, almost)
  fake.seedTokenAccount(tokenAccountOf(mint, address), mint, address, almost)
  fake.seedMetadata(metadataAccount, mint, 'DEXAGG Test Token 1', 'TST1', '')
  writeFileSync(
    join(folder, 'sets.json'),
    `${JSON.stringify(
      {
        version: 1,
        sets: [
          {
            number: 1,
            madeAt: '2026-11-25T10:00:00.000Z',
            anchor: null,
            tokens: [{ symbol: 'TST1', mint, metadataAccount }],
            pools: [],
            stock: [],
          },
        ],
      },
      null,
      2,
    )}\n`,
  )

  const run = await runTool(folder, ['--rpc', fake.url])
  expect(run.code, run.output).toBe(0)

  // Exactly one base unit was minted for TST1, and no mint or metadata was made.
  const tst1 = fake.transactions.filter((transaction) => transaction.minted.some((entry) => entry.mint === mint))
  expect(tst1).toHaveLength(1)
  expect(tst1[0]?.minted.map((entry) => entry.amount)).toEqual([1n])
  expect(fake.transactions.filter((transaction) => transaction.mints.length > 0)).toHaveLength(5)
  expect(fake.transactions.filter((transaction) => transaction.metadata.length > 0)).toHaveLength(5)

  // The amounts are exact: the whole supply, to the last base unit.
  expect(fake.mintInfo(mint)?.supply).toBe(SUPPLY)
  expect(fake.tokenAccountInfo(tokenAccountOf(mint, address))?.amount).toBe(SUPPLY)
  const saved = tokensOf(folder)
  expect(saved).toHaveLength(6)
  expect(saved[0]?.mint).toBe(mint)
})