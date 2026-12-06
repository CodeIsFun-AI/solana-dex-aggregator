// QA acceptance tests for SOLANADEXA-121: the devnet setup lock (architecture.md
// 13.7.2, 13.7.3, 13.7.6; technical-standards.md 14).
//
// The tool has no HTTP API: its outside surface is the documented command
// `npm run setup -- [options]`, the transactions it sends to the chain, its
// messages, its exit code, and the files it writes. This file is not part of
// devnet-setup/; a Playwright spec copies it into a clean clone of the commit
// under test and runs it there with the clone's own packages.
//
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the
// test, so no automated test calls devnet. The key folder is always a temporary
// folder given by DEXAGG_DEVNET_HOME.
//
// Two scenarios (Q-121-4, Q-121-6, Q-121-10, Q-121-11) check the lock through
// the lock module with fake timers, because the rule is about time: "a lock
// time exactly 5 minutes before now is held" and "the renewal stops when the
// run ends" cannot be seen from a real clock without waiting minutes. They
// use the same injected clock the run uses and the real lock files in a
// temporary folder.
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import type { Server } from 'node:http'
import type { AddressInfo } from 'node:net'
import {
  existsSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  rmSync,
  utimesSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterAll, expect, test as vitestTest, vi } from 'vitest'
import { PublicKey, VersionedTransaction } from '@solana/web3.js'

import {
  LOCK_MAX_SKEW_MS,
  LOCK_RENEW_MS,
  LockHeldError,
  LockLostError,
  acquireLock,
} from '../src/lock.js'

/** The root of the clone's devnet-setup/ project (this file is devnet-setup/qa-tests/…). */
const PROJECT_DIR = resolve(fileURLToPath(new URL('..', import.meta.url)))

/** Folders and servers made by the tests, removed at the end. */
const tempDirs: string[] = []
const running: Array<() => Promise<void>> = []

afterAll(async () => {
  for (const stop of running) await stop()
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true })
}, 120_000)

/** A test with room for several runs of the tool, each its own process. */
function test(title: string, run: () => Promise<void> | void): void {
  vitestTest(title, { timeout: 240_000 }, run)
}

// ---------------------------------------------------------------------------
// A fake devnet: a JSON-RPC HTTP server. It answers the calls a run makes for
// its lock and its token step with fixed, valid answers; it does not keep an
// account state, because the confirmed status is enough for the run to go on.
// Every answer is a success, so the run reaches its transaction sends. A test
// can run a hook before the answer of a chosen call, for example to take the
// lock over while the run works.
// ---------------------------------------------------------------------------

interface FakeDevnet {
  readonly url: string
  /** Every method asked for, in order. */
  readonly calls: string[]
  /** An error the hook threw, so a test can fail on it. */
  readonly hookError: () => unknown
  setBalance(lamports: bigint): void
}

interface FakeDevnetOptions {
  readonly balanceLamports?: bigint
  /**
   * Called before the answer of the first call of this method. The method the
   * test needs is `getLatestBlockhash`: the run asks for it inside its one send
   * function, right before it checks the lock.
   */
  readonly beforeFirst?: { readonly method: string; readonly run: () => void }
}

const METAPLEX_PROGRAM = 'metaqbxxUerdq28cj1RbAWkYQm3ybzjb6a8bt518x1s'

/** The data of a Metaplex metadata account by the 6.2 layout, so the run reads its symbol. */
function metadataData(mint: string, name: string, symbol: string, uri: string): Buffer {
  const text = (value: string): Buffer => {
    const bytes = Buffer.from(value, 'utf8')
    const length = Buffer.alloc(4)
    length.writeUInt32LE(bytes.length)
    return Buffer.concat([length, bytes])
  }
  return Buffer.concat([
    Buffer.from([4]),
    Buffer.alloc(32),
    new PublicKey(mint).toBuffer(),
    text(name),
    text(symbol),
    text(uri),
  ])
}

async function startFakeDevnet(options: FakeDevnetOptions = {}): Promise<FakeDevnet> {
  let balanceLamports = options.balanceLamports ?? 0n
  const calls: string[] = []
  // The accounts the run made with a send that the fake chain read: it keeps
  // only the metadata accounts, because the run reads their symbol back.
  const accounts = new Map<string, { owner: string; data: Buffer }>()
  let hookError: unknown = null
  let hooked = false

  const server: Server = createServer((request, response) => {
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

      if (!hooked && options.beforeFirst !== undefined && method === options.beforeFirst.method) {
        hooked = true
        try {
          options.beforeFirst.run()
        } catch (error) {
          hookError = error
        }
      }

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
              lamports: 5_616_720,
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
          // The run needs a signature text. The fake chain reads the Metaplex
          // instruction so that a new metadata account reads back its symbol;
          // a confirmed status is enough for every other instruction.
          try {
            const transaction = VersionedTransaction.deserialize(Buffer.from(String(params[0]), 'base64'))
            const keys = transaction.message.staticAccountKeys.map((account) => account.toBase58())
            for (const instruction of transaction.message.compiledInstructions) {
              if (keys[instruction.programIdIndex] !== METAPLEX_PROGRAM) continue
              const data = Buffer.from(instruction.data)
              const address = keys[instruction.accountKeyIndexes[0] as number] as string
              const mint = keys[instruction.accountKeyIndexes[1] as number] as string
              let offset = 1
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
              accounts.set(address, { owner: METAPLEX_PROGRAM, data: metadataData(mint, name, symbol, uri) })
            }
          } catch {
            // A transaction the fake cannot read still counts as confirmed; the
            // lock scenarios stop before any send anyway.
          }
          answer('1111111111111111111111111111111111111111111111111111111111111111')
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
    hookError: () => hookError,
    setBalance: (lamports) => {
      balanceLamports = lamports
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
  const dir = mkdtempSync(join(tmpdir(), 'qa-121-'))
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

/** Makes the key in a fresh folder: the first run of 13.7.2 stops after the key. */
async function folderWithKey(): Promise<string> {
  const folder = newFolder()
  const fake = await startFakeDevnet()
  const first = await runTool(folder, ['--rpc', fake.url])
  expect(first.code, first.output).toBe(0)
  expect(existsSync(join(folder, 'devnet-key.json')), 'the first run must make the key').toBe(true)
  expect(existsSync(join(folder, 'run.lock')), 'the first run must free its lock').toBe(false)
  return folder
}

// ---------------------------------------------------------------------------
// Lock file helpers, written here so the tests do not trust the tool's format.
// ---------------------------------------------------------------------------

const lockPathOf = (folder: string): string => join(folder, 'run.lock')
const setsPathOf = (folder: string): string => join(folder, 'sets.json')

function lockText(runId: string, startedAtMs: number, lockTimeMs: number): string {
  return `${JSON.stringify({
    runId,
    startedAt: new Date(startedAtMs).toISOString(),
    lockTime: new Date(lockTimeMs).toISOString(),
  })}\n`
}

interface LockContent {
  runId: string
  startedAt: string
  lockTime: string
}

function readLock(folder: string): LockContent {
  return JSON.parse(readFileSync(lockPathOf(folder), 'utf8')) as LockContent
}

function writeLock(folder: string, text: string): void {
  writeFileSync(lockPathOf(folder), text, { mode: 0o600 })
}

/** Runs the tool on a folder with a lock that must stop it: held, with no chain call. */
async function expectLockHeld(folder: string, expectedLedgerText: string): Promise<ToolRun> {
  const fake = await startFakeDevnet()
  const run = await runTool(folder, ['--rpc', fake.url])
  expect(run.code, `a held lock must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr, `the message must say another run is working:\n${run.output}`).toMatch(
    /Another setup run is working/i,
  )
  // The 13.7.6 content of "Lock held": the path, the lock time, and the 5-minute rule.
  expect(run.stderr).toContain(lockPathOf(folder))
  expect(run.stderr).toMatch(/lock time/i)
  expect(run.stderr).toMatch(/renews its lock every 30 seconds/i)
  expect(run.stderr).toMatch(/not renewed for 5 minutes/i)
  expect(fake.calls, 'a held lock must stop the run before any chain call').toEqual([])
  expect(readFileSync(lockPathOf(folder), 'utf8'), 'a held lock must stay byte for byte').toBe(
    expectedLedgerText,
  )
  return run
}

/** Runs the tool on a folder with a stale lock: it goes on and stops for the balance. */
async function expectLockTakenOver(folder: string): Promise<ToolRun> {
  const fake = await startFakeDevnet()
  const run = await runTool(folder, ['--rpc', fake.url])
  expect(run.code, `a stale lock must not stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr, 'the run must not stop for the lock').not.toMatch(/Another setup run is working/i)
  expect(run.stderr, 'the run must go on and stop for the balance').toContain('0.000000000 SOL')
  expect(fake.calls).toEqual(['getBalance'])
  expect(existsSync(lockPathOf(folder)), 'the run that took the lock over must free its own lock').toBe(false)
  return run
}

// ---------------------------------------------------------------------------
// Q-121-1 — Review finding R1-1: run A holds the lock, run B takes it over, and
// then A ends. B's lock file is unchanged byte for byte, and a run C started
// after that stops with "Lock held" and makes no chain call.
// ---------------------------------------------------------------------------

test('Q-121-1 technical, R1-1: a run that lost its lock leaves the other run\'s lock byte for byte, and the next run is held', async () => {
  const folder = await folderWithKey()
  const lockPath = lockPathOf(folder)
  // B's lock, as a run that took the lock over writes it: its own run ID and a
  // lock time of now, so it is held.
  const bLock = lockText('run-b-took-the-lock', Date.now(), Date.now())

  const fakeA = await startFakeDevnet({
    balanceLamports: 10n * 1_000_000_000n,
    beforeFirst: {
      method: 'getLatestBlockhash',
      run: () => writeLock(folder, bLock),
    },
  })
  const runA = await runTool(folder, ['--rpc', fakeA.url])
  expect(fakeA.hookError(), 'the test hook must not fail').toBeNull()

  // A lost its lock and stopped before its first transaction.
  expect(runA.code, `run A must stop after it lost its lock:\n${runA.output}`).toBe(1)
  expect(runA.stderr, runA.output).toMatch(/lost its lock/i)
  expect(fakeA.calls).not.toContain('sendTransaction')

  // B's lock is unchanged, byte for byte: A never deletes or changes it.
  expect(readFileSync(lockPath, 'utf8'), 'run A must leave B\'s lock byte for byte').toBe(bLock)

  // Run C starts now: it stops with "Lock held" and makes no chain call.
  const runC = await expectLockHeld(folder, bLock)
  expect(runC.stderr).toContain(new Date(Date.parse(JSON.parse(bLock).lockTime)).toISOString())
})

// ---------------------------------------------------------------------------
// Q-121-2 — The lock is taken over while the run works: it stops before its
// next transaction, with "Lock lost" and exit code 1. It sends no transaction,
// writes no result file, and leaves the other lock unchanged.
// ---------------------------------------------------------------------------

test('Q-121-2 technical, 13.7.2: a run whose lock is taken over stops before its next transaction and saves nothing more', async () => {
  const folder = await folderWithKey()
  const lockPath = lockPathOf(folder)
  const setsPath = setsPathOf(folder)
  const otherLock = lockText('run-that-took-over', Date.now(), Date.now())
  let savedAtTakeover: string | null = null
  let saveError: unknown = null

  const fake = await startFakeDevnet({
    balanceLamports: 10n * 1_000_000_000n,
    beforeFirst: {
      method: 'getLatestBlockhash',
      // Take the lock over after the run chose and saved its set, before its
      // first send.
      run: () => {
        try {
          savedAtTakeover = readFileSync(setsPath, 'utf8')
        } catch (error) {
          saveError = error
        }
        writeLock(folder, otherLock)
      },
    },
  })
  const run = await runTool(folder, ['--rpc', fake.url])
  expect(fake.hookError(), 'the test hook must not fail').toBeNull()
  expect(saveError, 'the set must be saved before the first transaction').toBeNull()
  expect(savedAtTakeover).not.toBeNull()

  expect(run.code, `a run that lost its lock must stop with exit code 1:\n${run.output}`).toBe(1)
  expect(run.stderr, run.output).toMatch(/lost its lock/i)
  // The 13.7.6 content of "Lock lost": the path, what happened, and what to do.
  expect(run.stderr).toContain(lockPath)
  expect(run.stderr).toMatch(/another run took the lock over|is gone/i)
  expect(run.stderr).toMatch(/what it saved before this point is kept/i)
  expect(run.stderr).toMatch(/wait until the other run ends/i)

  // No transaction after the takeover, no save after the takeover.
  expect(fake.calls, 'the run must send no transaction after it lost the lock').not.toContain('sendTransaction')
  expect(readFileSync(setsPath, 'utf8'), 'the run must not save after it lost the lock').toBe(
    savedAtTakeover as string,
  )
  // The other run's lock stays byte for byte.
  expect(readFileSync(lockPath, 'utf8'), 'the other run\'s lock must stay byte for byte').toBe(otherLock)
})

// ---------------------------------------------------------------------------
// Q-121-3 — The same when the lock file is deleted while the run works.
// ---------------------------------------------------------------------------

test('Q-121-3 technical, 13.7.2: a run whose lock file is deleted stops before its next transaction and makes no lock file again', async () => {
  const folder = await folderWithKey()
  const lockPath = lockPathOf(folder)
  const setsPath = setsPathOf(folder)
  let savedAtDelete: string | null = null

  const fake = await startFakeDevnet({
    balanceLamports: 10n * 1_000_000_000n,
    beforeFirst: {
      method: 'getLatestBlockhash',
      run: () => {
        savedAtDelete = readFileSync(setsPath, 'utf8')
        rmSync(lockPath, { force: true })
      },
    },
  })
  const run = await runTool(folder, ['--rpc', fake.url])
  expect(fake.hookError(), 'the test hook must not fail').toBeNull()

  expect(run.code, `a run that lost its lock must stop with exit code 1:\n${run.output}`).toBe(1)
  expect(run.stderr, run.output).toMatch(/lost its lock/i)
  expect(run.stderr).toContain(lockPath)
  expect(fake.calls, 'the run must send no transaction after the file is gone').not.toContain('sendTransaction')
  expect(readFileSync(setsPath, 'utf8'), 'the run must not save after the file is gone').toBe(
    savedAtDelete as string,
  )
  expect(existsSync(lockPath), 'the run must not make the lock file again').toBe(false)
})

// ---------------------------------------------------------------------------
// Q-121-12 — The lock is taken over after a send and before the next save: the
// run stops before that save. No save happens after the takeover and no more
// transaction is sent.
// ---------------------------------------------------------------------------

test('Q-121-12 technical, 13.7.2: a run whose lock is taken over before a save stops before that save', async () => {
  const folder = await folderWithKey()
  const lockPath = lockPathOf(folder)
  const setsPath = setsPathOf(folder)
  const otherLock = lockText('run-that-took-over', Date.now(), Date.now())
  let savedAtTakeover: string | null = null

  const fake = await startFakeDevnet({
    balanceLamports: 10n * 1_000_000_000n,
    beforeFirst: {
      method: 'getSignatureStatuses',
      // The first transaction is sent; the run then waits for its confirmation.
      // Take the lock over here: the save of the mint record that follows must
      // stop the run.
      run: () => {
        savedAtTakeover = readFileSync(setsPath, 'utf8')
        writeLock(folder, otherLock)
      },
    },
  })
  const run = await runTool(folder, ['--rpc', fake.url])
  expect(fake.hookError(), 'the test hook must not fail').toBeNull()

  expect(run.code, `a run that lost its lock must stop with exit code 1:\n${run.output}`).toBe(1)
  expect(run.stderr, run.output).toMatch(/lost its lock/i)
  // Exactly the one transaction of the first step was sent before the takeover.
  expect(fake.calls.filter((method) => method === 'sendTransaction')).toHaveLength(1)
  // The mint record was not saved: the save check stopped the run first.
  expect(readFileSync(setsPath, 'utf8'), 'the run must not save after it lost the lock').toBe(
    savedAtTakeover as string,
  )
  expect(readFileSync(lockPath, 'utf8'), 'the other run\'s lock must stay byte for byte').toBe(otherLock)
})

// ---------------------------------------------------------------------------
// Q-121-4 — A working run renews its lock. A second run that starts more than
// 5 minutes after the first run's start, while the first run still works,
// stops with "Lock held".
// ---------------------------------------------------------------------------

test('Q-121-4 technical, 13.7.2: a working run renews its lock, so a second run more than 5 minutes after the start is held', () => {
  const folder = newFolder()
  const t0 = Date.parse('2026-12-06T10:00:00.000Z')
  vi.useFakeTimers()
  vi.setSystemTime(t0)
  let lock: ReturnType<typeof acquireLock> | null = null
  try {
    lock = acquireLock(folder, () => Date.now())
    const first = readLock(folder)
    expect(Date.parse(first.lockTime), 'the new lock holds now').toBe(t0)

    // One renewal: the lock time moves to 30 seconds later, with the same run ID.
    vi.advanceTimersByTime(LOCK_RENEW_MS)
    const renewed = readLock(folder)
    expect(Date.parse(renewed.lockTime), 'the run renews its lock every 30 seconds').toBe(
      t0 + LOCK_RENEW_MS,
    )
    expect(renewed.runId).toBe(first.runId)

    // Just over 5 minutes after the first run's start. Without the renewals the
    // lock would be stale; with them, the second run is held.
    vi.advanceTimersByTime(LOCK_MAX_SKEW_MS + 1000 - LOCK_RENEW_MS)
    expect(Date.parse(readLock(folder).lockTime), 'the lock is renewed again').toBe(
      t0 + LOCK_MAX_SKEW_MS,
    )
    expect(
      () => acquireLock(folder, () => Date.now()),
      'a second run more than 5 minutes after the start must be held',
    ).toThrow(LockHeldError)
    expect(readLock(folder).runId, 'the second run must not change the first run\'s lock').toBe(
      first.runId,
    )
  } finally {
    lock?.release()
    vi.useRealTimers()
  }
})

// ---------------------------------------------------------------------------
// Q-121-5 — The 5-minute rule on both sides, from the outside: a lock time a
// few minutes before or after now is held; a lock time further away, or in
// 2099, is taken over.
// ---------------------------------------------------------------------------

test('Q-121-5 technical, 13.7.2: a lock within 5 minutes is held, and a lock further away or in 2099 is taken over', async () => {
  const now = Date.now()
  const heldCases: Array<[string, number]> = [
    ['4 minutes ago', now - 4 * 60 * 1000],
    ['4 minutes in the future', now + 4 * 60 * 1000],
  ]
  const takenCases: Array<[string, number]> = [
    ['6 minutes ago', now - 6 * 60 * 1000],
    ['6 minutes in the future', now + 6 * 60 * 1000],
    ['in 2099', Date.parse('2099-01-01T00:00:00.000Z')],
  ]

  for (const [label, lockTime] of heldCases) {
    const folder = await folderWithKey()
    const text = lockText('other-run', now, lockTime)
    writeLock(folder, text)
    const run = await expectLockHeld(folder, text)
    expect(run.stderr, `the message names the lock time (${label})`).toContain(
      new Date(lockTime).toISOString(),
    )
  }

  for (const [label, lockTime] of takenCases) {
    const folder = await folderWithKey()
    writeLock(folder, lockText('other-run', now, lockTime))
    const run = await expectLockTakenOver(folder)
    expect(run.stderr, `a lock ${label} must be taken over`).not.toMatch(
      /Another setup run is working/i,
    )
  }
})

// ---------------------------------------------------------------------------
// Q-121-6 — The exact limit, with a fixed clock: a lock time exactly 5 minutes
// before or after now is held; one millisecond more is taken over.
// ---------------------------------------------------------------------------

test('Q-121-6 technical, 13.7.2: a lock time exactly 5 minutes before or after now is held, and one millisecond more is taken over', () => {
  const t0 = Date.parse('2026-12-06T10:00:00.000Z')
  vi.useFakeTimers()
  vi.setSystemTime(t0)
  try {
    for (const offset of [-LOCK_MAX_SKEW_MS, LOCK_MAX_SKEW_MS]) {
      const folder = newFolder()
      writeLock(folder, lockText('other-run', t0, t0 + offset))
      expect(
        () => acquireLock(folder, () => t0),
        `a lock time exactly ${offset} ms from now must be held`,
      ).toThrow(LockHeldError)
    }

    for (const offset of [-LOCK_MAX_SKEW_MS - 1, LOCK_MAX_SKEW_MS + 1]) {
      const folder = newFolder()
      writeLock(folder, lockText('other-run', t0, t0 + offset))
      const lock = acquireLock(folder, () => t0)
      expect(lock.runId, 'the run must take the lock over').not.toBe('other-run')
      expect(readLock(folder).runId, 'the file must hold the new run\'s ID').toBe(lock.runId)
      lock.release()
    }
  } finally {
    vi.useRealTimers()
  }
})

// ---------------------------------------------------------------------------
// Q-121-7 — A lock with no readable time uses the time of the file's last
// change, with the same 5-minute rule.
// ---------------------------------------------------------------------------

test('Q-121-7 technical, 13.7.2: a lock with no readable time is held or taken over by the file time', async () => {
  const nowMs = Date.now()
  const heldFolder = await folderWithKey()
  writeFileSync(lockPathOf(heldFolder), 'not JSON at all\n', { mode: 0o600 })
  const heldTime = new Date(nowMs - 4 * 60 * 1000)
  utimesSync(lockPathOf(heldFolder), heldTime, heldTime)
  const heldText = readFileSync(lockPathOf(heldFolder), 'utf8')
  await expectLockHeld(heldFolder, heldText)

  const staleFolder = await folderWithKey()
  writeFileSync(lockPathOf(staleFolder), 'not JSON at all\n', { mode: 0o600 })
  const staleTime = new Date(nowMs - 6 * 60 * 1000)
  utimesSync(lockPathOf(staleFolder), staleTime, staleTime)
  await expectLockTakenOver(staleFolder)
})

// ---------------------------------------------------------------------------
// Q-121-8 — A lock in the form of SOLANADEXA-92 (only `startedAt`) uses that
// time, with the same 5-minute rule.
// ---------------------------------------------------------------------------

test('Q-121-8 technical, 13.7.2: a lock of the older form with only startedAt follows the 5-minute rule', async () => {
  const now = Date.now()
  const heldCases: Array<[string, number]> = [
    ['4 minutes ago', now - 4 * 60 * 1000],
    ['4 minutes in the future', now + 4 * 60 * 1000],
  ]
  const takenCases: Array<[string, number]> = [
    ['6 minutes ago', now - 6 * 60 * 1000],
    ['in 2099', Date.parse('2099-01-01T00:00:00.000Z')],
  ]

  for (const [, startedAt] of heldCases) {
    const folder = await folderWithKey()
    const text = `${JSON.stringify({ startedAt: new Date(startedAt).toISOString() })}\n`
    writeLock(folder, text)
    await expectLockHeld(folder, text)
  }

  for (const [, startedAt] of takenCases) {
    const folder = await folderWithKey()
    writeLock(folder, `${JSON.stringify({ startedAt: new Date(startedAt).toISOString() })}\n`)
    await expectLockTakenOver(folder)
  }
})

// ---------------------------------------------------------------------------
// Q-121-9 — The run frees its own lock at the end of every run, with exit
// code 0 and with exit code 1.
// ---------------------------------------------------------------------------

test('Q-121-9 technical, 13.7.2: the run frees its own lock with exit code 0 and with exit code 1', async () => {
  // Exit code 1: the balance is too low, so the run stops after it took the lock.
  const stoppedFolder = await folderWithKey()
  const lowFake = await startFakeDevnet()
  const stopped = await runTool(stoppedFolder, ['--rpc', lowFake.url])
  expect(stopped.code, stopped.output).toBe(1)
  expect(stopped.stderr).toMatch(/0\.000000000 SOL/)
  expect(existsSync(lockPathOf(stoppedFolder)), 'a run that stops must free its own lock').toBe(false)

  // Exit code 0: the run makes the token step and ends as planned.
  const doneFolder = await folderWithKey()
  const fundedFake = await startFakeDevnet({ balanceLamports: 10n * 1_000_000_000n })
  const done = await runTool(doneFolder, ['--rpc', fundedFake.url])
  expect(done.code, done.output).toBe(0)
  expect(fundedFake.calls, 'the run must work through its token step').toContain('sendTransaction')
  expect(existsSync(lockPathOf(doneFolder)), 'a run that ends as planned must free its own lock').toBe(false)
})

// ---------------------------------------------------------------------------
// Q-121-10 — After a run ends, its renewal stops: moving the timer on by
// several minutes writes nothing in the lock folder again.
// ---------------------------------------------------------------------------

test('Q-121-10 technical, 13.7.2: the renewal stops at the end of the run', () => {
  const folder = newFolder()
  const t0 = Date.parse('2026-12-06T10:00:00.000Z')
  vi.useFakeTimers()
  vi.setSystemTime(t0)
  try {
    const lock = acquireLock(folder, () => Date.now())
    vi.advanceTimersByTime(LOCK_RENEW_MS)
    lock.release()
    expect(existsSync(lockPathOf(folder)), 'the run freed its own lock').toBe(false)

    // Another run takes the lock after the first run ended. The first run's
    // renewal must not write over it.
    const nextRun = lockText('run-that-starts-later', t0, t0)
    writeLock(folder, nextRun)
    vi.advanceTimersByTime(10 * 60 * 1000)
    expect(readFileSync(lockPathOf(folder), 'utf8'), 'nothing may write the lock folder after the end').toBe(
      nextRun,
    )
    expect(readdirSync(folder), 'the ended run leaves only the other run\'s lock file').toEqual(['run.lock'])
    expect(vi.getTimerCount(), 'no renewal timer may be left after the end').toBe(0)
  } finally {
    vi.useRealTimers()
  }
})

// ---------------------------------------------------------------------------
// Q-121-11 — What to Build: a renewal that could not write the file stops the
// run at its next check with "Lock lost".
// ---------------------------------------------------------------------------

test('Q-121-11 technical, 13.7.2: a renewal that cannot write the file makes the next check report a lost lock', () => {
  const folder = newFolder()
  const t0 = Date.parse('2026-12-06T10:00:00.000Z')
  vi.useFakeTimers()
  vi.setSystemTime(t0)
  let lock: ReturnType<typeof acquireLock> | null = null
  try {
    lock = acquireLock(folder, () => Date.now(), {
      writeLock() {
        // The renewal write fails, as after a full disk or a lost permission.
        throw new Error('the lock file cannot be written')
      },
    })
    vi.advanceTimersByTime(LOCK_RENEW_MS)
    expect(
      () => lock?.check(),
      'the next check must report the lost lock',
    ).toThrow(LockLostError)
  } finally {
    lock?.release()
    vi.useRealTimers()
  }
})
