// QA acceptance tests for SOLANADEXA-125: the devnet setup tool decides the
// missing token supply by the mint's supply, not by the amount in the key's
// token account (architecture.md 13.7.5; technical-standards.md 14).
//
// The tool has no HTTP API: its outside surface is the documented command
// `npm run setup -- [options]`, the transactions it sends to the chain, its
// messages, its exit code, and the files it writes. This file is not part of
// devnet-setup/; a Playwright spec copies it into a clean clone of the commit
// under test and runs it there with the clone's own packages.
//
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the
// test, so no automated test calls devnet. The fake server reads the version 0
// transactions the tool signs and keeps an account state: mints, SPL token
// accounts, and Metaplex metadata accounts. It can also lower an account's
// amount or raise a mint's supply, the way a pool, the stock, or an outside
// mint changes the chain between two runs. The key folder is always a
// temporary folder given by DEXAGG_DEVNET_HOME.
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
const ONE_TOKEN = 10n ** 6n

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
  /** Lowers an SPL token account's amount, as a pool or the stock taking tokens out does. */
  takeFromTokenAccount(address: string, amount: bigint): void
  /** Raises a mint's supply, as a mint from outside the tool does. */
  raiseMintSupply(address: string, amount: bigint): void
  /** The owner program of an account, or null when it is not there. */
  ownerOf(address: string): string | null
  /** A mint's data as an outside reader sees it, or null. */
  mintInfo(address: string): { decimals: number; supply: bigint; authority: string; freezeAuthority: string | null } | null
  /** An SPL token account's data as an outside reader sees it, or null. */
  tokenAccountInfo(address: string): { mint: string; owner: string; amount: bigint } | null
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
        const symbol = readText()
        const uri = readText()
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
    takeFromTokenAccount: (address, amount) => {
      const account = accounts.get(address)
      if (account === undefined) throw new Error(`no token account ${address} to take tokens from`)
      const held = account.data.readBigUInt64LE(64)
      if (amount > held) throw new Error(`cannot take ${amount} from ${address}, which holds ${held}`)
      account.data.writeBigUInt64LE(held - amount, 64)
    },
    raiseMintSupply: (address, amount) => {
      const account = accounts.get(address)
      if (account === undefined) throw new Error(`no mint ${address} to raise the supply of`)
      account.data.writeBigUInt64LE(account.data.readBigUInt64LE(36) + amount, 36)
    },
    ownerOf: (address) => accounts.get(address)?.owner ?? null,
    mintInfo,
    tokenAccountInfo,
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
  const dir = mkdtempSync(join(tmpdir(), 'qa-125-'))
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
    pools: unknown[]
    stock: unknown[]
  }>
}

function readSets(folder: string): SavedFile {
  return JSON.parse(readFileSync(join(folder, 'sets.json'), 'utf8')) as SavedFile
}

function readSetsText(folder: string): string {
  return readFileSync(join(folder, 'sets.json'), 'utf8')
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

/** The number of transactions the tool sent, and the part of them that made supply. */
function chainState(fake: FakeDevnet): { sent: number; minted: number; madeMints: number } {
  return {
    sent: fake.transactions.length,
    minted: fake.transactions.flatMap((transaction) => transaction.minted).length,
    madeMints: fake.transactions.flatMap((transaction) => transaction.mints).length,
  }
}

// ---------------------------------------------------------------------------
// Q-125-1 — SOLANADEXA-17 AC 7 and the Reviewer's probe (R1-1): after 1,000,000
// TST1 leave the key's token account, a later run sends no mint transaction,
// ends with exit code 0, leaves sets.json byte for byte, and every mint supply
// stays exactly 1,000,000,000,000,000 base units.
// ---------------------------------------------------------------------------

test('Q-125-1 R1-1 probe: a run after tokens left the key token account mints nothing and changes no token', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const tokens = tokensOf(folder)
  expect(tokens.map((token) => token.symbol)).toEqual([...SYMBOLS])
  const tst1 = tokens[0]?.mint as string
  const tst1Account = tokenAccountOf(tst1, address)
  expect(fake.mintInfo(tst1)?.supply).toBe(SUPPLY)
  expect(fake.tokenAccountInfo(tst1Account)?.amount).toBe(SUPPLY)

  // 1,000,000 TST1 leave the key's token account: a pool or the stock took
  // them out. The mint's supply does not change.
  const left = 1_000_000n * ONE_TOKEN
  fake.takeFromTokenAccount(tst1Account, left)
  expect(fake.tokenAccountInfo(tst1Account)?.amount).toBe(SUPPLY - left)

  const fileBefore = readSetsText(folder)
  const before = chainState(fake)

  const second = await runTool(folder, ['--rpc', fake.url])

  expect(second.code, second.output).toBe(0)
  // No transaction at all: no mint, no supply, nothing made.
  expect(chainState(fake)).toEqual(before)
  // The result file is unchanged, byte for byte.
  expect(readSetsText(folder)).toBe(fileBefore)
  // Every mint supply stays exactly the whole supply.
  for (const token of tokens) {
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
  // The run did not put the spent tokens back.
  expect(fake.tokenAccountInfo(tst1Account)?.amount).toBe(SUPPLY - left)
  expect(second.stdout).toContain('6 of 6 tokens')
})

// ---------------------------------------------------------------------------
// Q-125-2 — technical: the same holds when every key token account was partly
// spent, and one of them holds 0.
// ---------------------------------------------------------------------------

test('Q-125-2 every key token account partly spent, one at 0: the run mints nothing', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const tokens = tokensOf(folder)
  expect(tokens).toHaveLength(6)

  // TST1 holds 0; every other token keeps only part of its supply.
  for (const [index, token] of tokens.entries()) {
    const account = tokenAccountOf(token.mint, address)
    // 1,000,000 tokens leave every account; the first account is emptied.
    const spent = index === 0 ? SUPPLY : 1_000_000n * ONE_TOKEN
    fake.takeFromTokenAccount(account, spent)
  }
  const accountsBefore = tokens.map((token) => fake.tokenAccountInfo(tokenAccountOf(token.mint, address))?.amount)
  expect(accountsBefore[0]).toBe(0n)
  expect(accountsBefore[1]).toBe(SUPPLY - 1_000_000n * ONE_TOKEN)

  const fileBefore = readSetsText(folder)
  const before = chainState(fake)

  const second = await runTool(folder, ['--rpc', fake.url])

  expect(second.code, second.output).toBe(0)
  expect(chainState(fake)).toEqual(before)
  expect(readSetsText(folder)).toBe(fileBefore)
  for (const token of tokens) {
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
  // The spent amounts stay as they were.
  expect(tokens.map((token) => fake.tokenAccountInfo(tokenAccountOf(token.mint, address))?.amount)).toEqual(accountsBefore)
})

// ---------------------------------------------------------------------------
// Q-125-3 — technical: a mint whose supply is above 1,000,000,000 tokens gets
// no mint, and its supply stays as it is.
// ---------------------------------------------------------------------------

test('Q-125-3 a mint with supply above 1,000,000,000 tokens gets no mint and keeps its supply', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const tokens = tokensOf(folder)
  const above = tokens[2]?.mint as string
  const extra = 5_000_000n * ONE_TOKEN
  fake.raiseMintSupply(above, extra)
  // Its token account is empty too: the account amount must not matter.
  fake.takeFromTokenAccount(tokenAccountOf(above, address), SUPPLY)
  expect(fake.mintInfo(above)?.supply).toBe(SUPPLY + extra)

  const fileBefore = readSetsText(folder)
  const before = chainState(fake)

  const run = await runTool(folder, ['--rpc', fake.url])

  expect(run.code, run.output).toBe(0)
  expect(chainState(fake)).toEqual(before)
  expect(readSetsText(folder)).toBe(fileBefore)
  expect(fake.mintInfo(above)?.supply).toBe(SUPPLY + extra)
  // The tool never burns tokens: the account stays empty.
  expect(fake.tokenAccountInfo(tokenAccountOf(above, address))?.amount).toBe(0n)
  for (const token of tokens) {
    if (token.mint === above) continue
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
})

// ---------------------------------------------------------------------------
// Q-125-4 — technical: a mint with no supply yet (a run stopped after the mint
// and its metadata) gets exactly 1,000,000,000 tokens in the key's token
// account, as today.
// ---------------------------------------------------------------------------

test('Q-125-4 a mint with no supply yet gets exactly the whole supply in the key token account', async () => {
  // The third transaction is the supply of TST1: it fails at the chain, so the
  // run stops after TST1's mint and metadata.
  const fake = await startFakeDevnet({ failSend: { at: 3, kind: 'server' } })
  const { folder, address } = await folderWithFundedKey(fake)

  const stopped = await runTool(folder, ['--rpc', fake.url])
  expect(stopped.code, stopped.output).toBe(1)

  const afterStop = tokensOf(folder)
  expect(afterStop).toHaveLength(1)
  const mint = afterStop[0]?.mint as string
  expect(afterStop[0]?.symbol).toBe('TST1')
  expect(afterStop[0]?.metadataAccount).not.toBeNull()
  expect(fake.mintInfo(mint)?.supply).toBe(0n)
  // The supply transaction also makes the key's token account, so at the stop
  // the account may not be there yet, or holds nothing.
  expect(fake.tokenAccountInfo(tokenAccountOf(mint, address))?.amount ?? 0n).toBe(0n)

  fake.setFailSend(null)
  const wentOn = await runTool(folder, ['--rpc', fake.url])

  expect(wentOn.code, wentOn.output).toBe(0)
  // Exactly one MintTo for TST1, for the whole supply, into the key's account.
  const tst1Mints = fake.transactions.flatMap((transaction) => transaction.minted).filter((entry) => entry.mint === mint)
  expect(tst1Mints).toHaveLength(1)
  expect(tst1Mints[0]?.amount).toBe(SUPPLY)
  expect(tst1Mints[0]?.destination).toBe(tokenAccountOf(mint, address))
  expect(fake.mintInfo(mint)?.supply).toBe(SUPPLY)
  expect(fake.tokenAccountInfo(tokenAccountOf(mint, address))?.amount).toBe(SUPPLY)
  // The mint itself was not made again.
  expect(fake.transactions.flatMap((transaction) => transaction.mints).filter((entry) => entry.address === mint)).toHaveLength(1)
  expect(tokensOf(folder)).toHaveLength(6)
})

// ---------------------------------------------------------------------------
// Q-125-5 — technical: a mint with part of its supply (400,000,000 tokens) gets
// only the difference: its supply is then exactly 1,000,000,000 tokens.
// ---------------------------------------------------------------------------

test('Q-125-5 a mint with part of its supply gets only the difference', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const tokens = tokensOf(folder)
  const mint = tokens[1]?.mint as string
  const account = tokenAccountOf(mint, address)

  // The mint holds 400,000,000 tokens in its supply, and the key's account
  // holds the same part: an outside mint made only that much.
  const part = 400_000_000n * ONE_TOKEN
  fake.takeFromTokenAccount(account, SUPPLY - part)
  fake.seedMint(mint, DECIMALS, address, part)
  expect(fake.mintInfo(mint)?.supply).toBe(part)
  expect(fake.tokenAccountInfo(account)?.amount).toBe(part)

  const before = chainState(fake)
  const run = await runTool(folder, ['--rpc', fake.url])

  expect(run.code, run.output).toBe(0)
  // Exactly one mint transaction, and it minted only the difference.
  expect(fake.transactions.length).toBe(before.sent + 1)
  const added = fake.transactions.slice(before.sent).flatMap((transaction) => transaction.minted)
  expect(added).toHaveLength(1)
  expect(added[0]?.mint).toBe(mint)
  expect(added[0]?.amount).toBe(SUPPLY - part)
  expect(added[0]?.destination).toBe(account)
  // The supply is now exactly 1,000,000,000 tokens.
  expect(fake.mintInfo(mint)?.supply).toBe(SUPPLY)
  expect(fake.tokenAccountInfo(account)?.amount).toBe(SUPPLY)
  for (const token of tokens) {
    expect(fake.mintInfo(token.mint)?.supply).toBe(SUPPLY)
  }
})

// ---------------------------------------------------------------------------
// Q-125-6 — technical: the SOL needed of the balance check (13.7.6) does not
// change when the key's token accounts were partly spent.
// ---------------------------------------------------------------------------

test('Q-125-6 the SOL needed stays the same after the key token accounts were partly spent', async () => {
  const fake = await startFakeDevnet()
  const { folder, address } = await folderWithFundedKey(fake)

  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  const tokens = tokensOf(folder)

  // Below the needed amount for the pools that are still missing: the run
  // stops before it starts and says how much it needs.
  const low = 500_000_000n // 0.5 SOL
  fake.setBalance(low)
  const beforeSpending = await runTool(folder, ['--rpc', fake.url])
  expect(beforeSpending.code, beforeSpending.output).toBe(1)
  const neededBefore = solFigures(beforeSpending.stderr)
  expect(neededBefore.length, beforeSpending.stderr).toBeGreaterThan(0)

  // Every key token account is partly spent, one to 0.
  for (const [index, token] of tokens.entries()) {
    const account = tokenAccountOf(token.mint, address)
    fake.takeFromTokenAccount(account, index === 0 ? SUPPLY : SUPPLY / 2n)
  }

  fake.setBalance(low)
  const afterSpending = await runTool(folder, ['--rpc', fake.url])
  expect(afterSpending.code, afterSpending.output).toBe(1)
  const neededAfter = solFigures(afterSpending.stderr)
  // The same balance and the same needed SOL: the spent token amounts do not
  // add to what the run needs.
  expect(neededAfter).toEqual(neededBefore)

  // With 1 SOL the run goes on, as the needed amount is below it.
  fake.setBalance(1_000_000_000n)
  const wentOn = await runTool(folder, ['--rpc', fake.url])
  expect(wentOn.code, wentOn.output).toBe(0)
})

/** The SOL amounts a message names, in the order they appear. */
function solFigures(message: string): string[] {
  const figures: string[] = []
  const pattern = /(\d+(?:\.\d+)?) SOL/g
  let match = pattern.exec(message)
  while (match !== null) {
    figures.push(match[1] as string)
    match = pattern.exec(message)
  }
  return figures
}
