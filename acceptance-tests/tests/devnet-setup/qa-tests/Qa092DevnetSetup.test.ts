// QA acceptance tests for SOLANADEXA-92: the devnet setup tool base (architecture.md 13.7,
// technical-standards.md 14). The tool has no HTTP API: its outside surface is the documented
// command `npm run setup -- [options]`, its messages, its exit code, and the files it writes.
// This file is not part of devnet-setup/; a Playwright spec copies it into a clean clone of the
// commit under test and runs it there. Every chain answer comes from a fake JSON-RPC server on
// 127.0.0.1, so no automated test calls devnet. The key folder is always a temporary folder given
// by DEXAGG_DEVNET_HOME.
import { spawn } from 'node:child_process'
import { createServer } from 'node:http'
import type { AddressInfo } from 'node:net'
import {
  existsSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterAll, expect, test } from 'vitest'

import { readResultFile, writeResultFile, type ResultFile } from '../src/result-file.js'

/** The root of the clone's devnet-setup/ project (this file is devnet-setup/qa-tests/…). */
const PROJECT_DIR = resolve(fileURLToPath(new URL('..', import.meta.url)))
/** The repository root of the clone. */
const REPO_DIR = resolve(PROJECT_DIR, '..')

/** Folders and servers made by the tests, removed at the end. */
const tempDirs: string[] = []
const running: Array<() => Promise<void>> = []

afterAll(async () => {
  for (const stop of running) await stop()
  for (const dir of tempDirs) rmSync(dir, { recursive: true, force: true })
}, 120_000)

// ---------------------------------------------------------------------------
// A fake devnet: a JSON-RPC HTTP server that answers getBalance and
// getAccountInfo. It records every method it was asked for.
// ---------------------------------------------------------------------------

interface FakeDevnet {
  readonly url: string
  readonly calls: string[]
  setBalance(lamports: number): void
}

async function startFakeDevnet(balanceLamports = 0): Promise<FakeDevnet> {
  let balance = balanceLamports
  const calls: string[] = []
  const server = createServer((request, response) => {
    let body = ''
    request.on('data', (chunk) => {
      body += chunk
    })
    request.on('end', () => {
      let call: { id?: unknown; method?: unknown } = {}
      try {
        call = JSON.parse(body) as { id?: unknown; method?: unknown }
      } catch {
        response.statusCode = 400
        response.end('not json')
        return
      }
      const method = String(call.method)
      calls.push(method)
      let result: unknown
      if (method === 'getBalance') {
        result = { context: { slot: 1 }, value: balance }
      } else if (method === 'getAccountInfo') {
        result = { context: { slot: 1 }, value: null }
      } else {
        response.setHeader('content-type', 'application/json')
        response.end(JSON.stringify({ jsonrpc: '2.0', id: call.id ?? 1, error: { code: -32601, message: 'unknown method' } }))
        return
      }
      response.setHeader('content-type', 'application/json')
      response.end(JSON.stringify({ jsonrpc: '2.0', id: call.id ?? 1, result }))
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
    setBalance: (lamports) => {
      balance = lamports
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
  const dir = mkdtempSync(join(tmpdir(), 'qa-092-'))
  tempDirs.push(dir)
  return dir
}

/** The environment of the child, without any proxy that could catch 127.0.0.1. */
function childEnv(folder: string | null, extra: Record<string, string> = {}): NodeJS.ProcessEnv {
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
  if (folder !== null) env['DEXAGG_DEVNET_HOME'] = folder
  return { ...env, ...extra }
}

function runTool(folder: string | null, args: string[]): Promise<ToolRun> {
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

// ---------------------------------------------------------------------------
// Small independent helpers: base58, and the key file of the tool.
// ---------------------------------------------------------------------------

const BASE58_ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'

/** Base58 text of some bytes, written here so the tests do not trust the tool's own encoder. */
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

interface KeyFile {
  readonly bytes: number[]
  readonly seed: Uint8Array
  readonly publicKey: Uint8Array
  /** The public address: base58 of the public key half. */
  readonly address: string
}

function readKeyFile(folder: string): KeyFile {
  const path = join(folder, 'devnet-key.json')
  const value: unknown = JSON.parse(readFileSync(path, 'utf8'))
  expect(Array.isArray(value), `the key file must hold a JSON list: ${String(value)}`).toBe(true)
  const bytes = value as number[]
  expect(bytes.length, 'the key file must hold the 64 bytes of an Ed25519 keypair').toBe(64)
  for (const byte of bytes) {
    expect(Number.isInteger(byte) && byte >= 0 && byte <= 255, `a key byte is not 0..255: ${String(byte)}`).toBe(true)
  }
  const seed = Uint8Array.from(bytes.slice(0, 32))
  const publicKey = Uint8Array.from(bytes.slice(32))
  return { bytes, seed, publicKey, address: base58(publicKey) }
}

function mode(path: string): number {
  return statSync(path).mode & 0o777
}

/** Finds a file by name anywhere under a folder. */
function findByName(dir: string, name: string): string[] {
  const found: string[] = []
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    if (entry.name === 'node_modules' || entry.name === '.git') continue
    const path = join(dir, entry.name)
    if (entry.isDirectory()) found.push(...findByName(path, name))
    else if (entry.name === name) found.push(path)
  }
  return found
}

/** The six token costs plus the five pool costs: what a whole empty set needs (13.7.6). */
const WHOLE_SET_LAMPORTS = 1_720_000_000n
/** The spare a run needs above the cost of what is missing (13.7.6). */
const LIMIT_LAMPORTS = WHOLE_SET_LAMPORTS + 10_000_000n

/** Makes the first run in a fresh folder and returns the folder, the run, and the key. */
async function firstRun(): Promise<{ folder: string; run: ToolRun; key: KeyFile }> {
  const folder = newFolder()
  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])
  return { folder, run, key: readKeyFile(folder) }
}

// ---------------------------------------------------------------------------
// Scenarios.
// ---------------------------------------------------------------------------

test('Q-092-1 SOLANADEXA-17 AC 5: the first run makes a devnet-only key, prints its public address and the next steps, and stops', async () => {
  const folder = newFolder()
  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `the first run must end as planned (exit 0):\n${run.output}`).toBe(0)
  expect(run.stderr, `the first run must not report a problem:\n${run.output}`).not.toMatch(/unexpected error|cannot be made/i)
  expect(devnet.calls, 'the first run must make no chain call').toEqual([])

  const key = readKeyFile(folder)
  // The key is in the folder, outside the repository, never in git.
  expect(folder.startsWith(REPO_DIR + sep), 'the key folder must be outside the repository').toBe(false)
  expect(pathInsideRepo(join(folder, 'devnet-key.json')), 'no key file may be inside the repository').toBe(false)

  // File and folder modes of 13.7.2.
  expect(mode(folder), 'the key folder must have mode 700').toBe(0o700)
  expect(mode(join(folder, 'devnet-key.json')), 'the key file must have mode 600').toBe(0o600)

  // The message holds the public address, the devnet-only rule, and the next steps.
  expect(run.stdout).toContain(key.address)
  expect(run.stdout).toMatch(/only for devnet/i)
  expect(run.stdout).toContain('https://faucet.solana.com')
  expect(run.stdout).toContain('--wallet')
  expect(run.stdout).toContain('10 devnet SOL')
  // Nothing was made: no result file.
  expect(existsSync(join(folder, 'sets.json')), 'the first run must only make the key').toBe(false)
  // No key or result file anywhere in the repository (the key is never in git).
  expect(findByName(REPO_DIR, 'devnet-key.json')).toEqual([])
  expect(findByName(REPO_DIR, 'sets.json')).toEqual([])
}, 120_000)

function pathInsideRepo(path: string): boolean {
  return resolve(path) === REPO_DIR || resolve(path).startsWith(REPO_DIR + sep)
}

test('Q-092-2 technical: a key folder inside the repository is refused', async () => {
  const devnet = await startFakeDevnet(0)
  const folder = join(PROJECT_DIR, 'qa-folder-inside-repository')

  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `a folder inside the repository must stop the run:\n${run.output}`).toBe(1)
  expect(run.output).toContain(folder)
  expect(run.output).toMatch(/inside the repository/i)
  expect(existsSync(folder), 'the refused folder must not be made').toBe(false)
  expect(devnet.calls, 'a refused folder must not reach the chain').toEqual([])
}, 120_000)

test('Q-092-12 technical, 13.7.1: a wrong option or value stops before any chain call and names the option', async () => {
  const folder = newFolder()
  const devnet = await startFakeDevnet(0)
  const cases: Array<[string[], string]> = [
    [['--rpc', 'ftp://example.org'], '--rpc'],
    [['--rpc'], '--rpc'],
    [['--wallet', 'not-an-address'], '--wallet'],
    [['--set', '0'], '--set'],
    [['--set', '1', '--new-set'], '--set'],
    [['--unknown-option'], '--unknown-option'],
  ]

  for (const [args, option] of cases) {
    const run = await runTool(folder, args)
    expect(run.code, `a wrong option must stop the run (${args.join(' ')}):\n${run.output}`).toBe(1)
    expect(run.output, `the message must name ${option}:\n${run.output}`).toContain(option)
  }
  expect(devnet.calls, 'a wrong option must stop the run before any chain call').toEqual([])
  expect(existsSync(join(folder, 'devnet-key.json')), 'a wrong option must stop the run before any file is made').toBe(false)
}, 120_000)

test('Q-092-13 technical, 13.7.1: a set that does not exist stops before any chain call', async () => {
  const { folder } = await firstRun()
  const devnet = await startFakeDevnet(0)

  const run = await runTool(folder, ['--set', '2', '--rpc', devnet.url])

  expect(run.code, `a missing set must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr).toContain('--set 2')
  expect(run.stderr).toMatch(/does not exist/i)
  expect(devnet.calls, 'a missing set must stop the run before any chain call').toEqual([])
  expect(existsSync(join(folder, 'sets.json')), 'a missing set must not make a result file').toBe(false)
}, 120_000)

test('Q-092-3 SOLANADEXA-17 AC 9, first part: too little SOL stops with the message that gives the public address', async () => {
  const { folder, run: first, key } = await firstRun()
  expect(first.code, first.output).toBe(0)

  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `too little SOL must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr).toContain(key.address)
  expect(run.stderr).toContain('0.000000000 SOL')
  expect(run.stderr).toContain('1.720000000 SOL')
  expect(run.stderr).toContain('https://faucet.solana.com')
  expect(run.stderr).toMatch(/made so far is kept/i)

  // What the tool made is kept: the set it chose is saved and is a valid result file.
  const saved = readResultFile(join(folder, 'sets.json'))
  expect(saved.sets.map((set) => set.number)).toEqual([1])
  expect(saved.sets[0]?.tokens).toEqual([])
  expect(saved.sets[0]?.pools).toEqual([])
  expect(saved.sets[0]?.stock).toEqual([])

  // The chain was asked only for the balance (no saved account yet).
  expect(devnet.calls).toEqual(['getBalance'])
  // The key was not changed.
  expect(readKeyFile(folder).bytes).toEqual(key.bytes)
}, 120_000)

test('Q-092-4 SOLANADEXA-17 AC 9: one lamport below the cost plus the spare stops', async () => {
  const { folder } = await firstRun()
  const devnet = await startFakeDevnet(Number(LIMIT_LAMPORTS - 1n))

  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `one lamport short must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr).toContain('1.729999999 SOL')
  expect(run.stderr).toContain('1.720000000 SOL')
}, 120_000)

test('Q-092-5 SOLANADEXA-17 AC 9: at the cost plus the spare the run goes on and lists what is missing', async () => {
  const { folder } = await firstRun()
  const devnet = await startFakeDevnet(Number(LIMIT_LAMPORTS))

  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `a balance at the limit must not stop the run:\n${run.output}`).toBe(0)
  expect(run.stdout).toContain('Set 1')
  expect(run.stdout).toContain('Needed for the missing parts: 1.720000000 SOL')
  expect(run.stdout).toContain('1.730000000 SOL')
}, 120_000)

test('Q-092-6 technical: the secret key is never printed, on the first run and on a later run', async () => {
  const first = await firstRun()
  expect(first.run.code, first.run.output).toBe(0)

  const devnet = await startFakeDevnet(0)
  const second = await runTool(first.folder, ['--rpc', devnet.url])

  const key = first.key
  const whole = Uint8Array.from(key.bytes)
  const forms = [
    JSON.stringify(key.bytes),
    key.bytes.join(','),
    key.bytes.join(', '),
    key.bytes.join(' '),
    Buffer.from(key.seed).toString('base64'),
    Buffer.from(key.seed).toString('base64url'),
    Buffer.from(whole).toString('base64'),
    Buffer.from(whole).toString('base64url'),
    base58(key.seed),
    base58(whole),
    Buffer.from(key.seed).toString('hex'),
  ].filter((form) => form.length > 0)

  for (const run of [first.run, second]) {
    for (const form of forms) {
      expect(run.output, `the secret key must never be printed (form ${form.slice(0, 12)}…):\n${run.output}`).not.toContain(form)
    }
  }
  // Sanity: the first run does print the public address, so the check above is not empty.
  expect(first.run.stdout).toContain(key.address)
  expect(second.output).toContain(key.address)
}, 120_000)

test('Q-092-7 technical: a second run while the lock is held stops and names the lock file', async () => {
  const { folder } = await firstRun()
  const lockPath = join(folder, 'run.lock')
  const lockText = `${JSON.stringify({ startedAt: new Date(Date.now() - 5_000).toISOString() })}\n`
  writeFileSync(lockPath, lockText, { mode: 0o600 })

  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `a held lock must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr).toContain(lockPath)
  expect(run.stderr).toMatch(/Another setup run is working/i)
  expect(devnet.calls, 'a held lock must stop the run before any chain call').toEqual([])
  expect(readFileSync(lockPath, 'utf8'), 'the stopped run must leave the other run\'s lock alone').toBe(lockText)
}, 120_000)

test('Q-092-8 technical: a lock older than 30 minutes is taken over', async () => {
  const { folder } = await firstRun()
  const lockPath = join(folder, 'run.lock')
  writeFileSync(
    lockPath,
    `${JSON.stringify({ startedAt: new Date(Date.now() - 31 * 60 * 1000).toISOString() })}\n`,
    { mode: 0o600 },
  )

  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `an old lock must not stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr, 'the run must go on and stop for the balance, not for the lock').not.toMatch(
    /Another setup run is working/i,
  )
  expect(run.stderr).toContain('0.000000000 SOL')
  expect(devnet.calls).toEqual(['getBalance'])
  expect(existsSync(lockPath), 'the run that took the lock over must free it when it ends').toBe(false)
}, 120_000)

test('Q-092-9 technical: a lock younger than 30 minutes is held', async () => {
  const { folder } = await firstRun()
  const lockPath = join(folder, 'run.lock')
  writeFileSync(
    lockPath,
    `${JSON.stringify({ startedAt: new Date(Date.now() - 29 * 60 * 1000).toISOString() })}\n`,
    { mode: 0o600 },
  )

  const devnet = await startFakeDevnet(0)
  const run = await runTool(folder, ['--rpc', devnet.url])

  expect(run.code, `a lock younger than 30 minutes must stop the run:\n${run.output}`).toBe(1)
  expect(run.stderr).toMatch(/Another setup run is working/i)
  expect(devnet.calls).toEqual([])
}, 120_000)

test('Q-092-10 technical: a crash in the new-file write keeps the old result file whole', () => {
  const { setsPath, oldText } = prepareResultFile()

  expect(() =>
    writeResultFile(setsPath, nextResultFile(), {
      writeFile() {
        throw new Error('the disk went away')
      },
      rename() {
        throw new Error('must not be reached')
      },
      remove() {
        // nothing to remove: the new file was never written
      },
    }),
  ).toThrow(/could not be saved/i)

  expect(readFileSync(setsPath, 'utf8'), 'the old result file must not change').toBe(oldText)
  expect(readResultFile(setsPath).sets.map((set) => set.number), 'the old result file must stay valid').toEqual([1])
}, 120_000)

test('Q-092-11 technical: a crash at the rename keeps the old result file whole', () => {
  const { setsPath, oldText } = prepareResultFile()

  expect(() =>
    writeResultFile(setsPath, nextResultFile(), {
      writeFile(path, text) {
        writeFileSync(path, text)
      },
      rename() {
        throw new Error('the machine lost power')
      },
      remove(path) {
        rmSync(path, { force: true })
      },
    }),
  ).toThrow(/could not be saved/i)

  expect(readFileSync(setsPath, 'utf8'), 'the old result file must not change').toBe(oldText)
  expect(readResultFile(setsPath).sets.map((set) => set.number)).toEqual([1])
  const leftovers = readdirSync(join(setsPath, '..')).filter((name) => name.startsWith('sets.json.'))
  expect(leftovers, 'a clean stop leaves no half-written result file').toEqual([])
}, 120_000)

function prepareResultFile(): { setsPath: string; oldText: string } {
  const folder = newFolder()
  const setsPath = join(folder, 'sets.json')
  const old: ResultFile = {
    version: 1,
    sets: [
      {
        number: 1,
        madeAt: '2026-01-01T00:00:00.000Z',
        anchor: null,
        tokens: [],
        pools: [],
        stock: [],
      },
    ],
  }
  const oldText = `${JSON.stringify(old, null, 2)}\n`
  writeFileSync(setsPath, oldText)
  return { setsPath, oldText }
}

function nextResultFile(): ResultFile {
  return {
    version: 1,
    sets: [
      {
        number: 1,
        madeAt: '2026-01-01T00:00:00.000Z',
        anchor: null,
        tokens: [],
        pools: [],
        stock: [],
      },
      {
        number: 2,
        madeAt: '2026-01-01T00:00:01.000Z',
        anchor: null,
        tokens: [],
        pools: [],
        stock: [],
      },
    ],
  }
}
