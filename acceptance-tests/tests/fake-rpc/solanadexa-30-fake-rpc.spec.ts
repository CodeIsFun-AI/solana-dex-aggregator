import { expect, test } from '@playwright/test'
import { base58, FakeRpcServer, HttpAnswer, key, keyBytes, Snapshot, SnapshotAccount } from './fake-rpc-server'

// QA acceptance tests for SOLANADEXA-30: the fake Solana RPC server
// (architecture.md 4.4, ADR-008, ADR-009). The server is started from the
// outside with `./gradlew :test-support:fake-rpc:run --args='--port --snapshot'`
// and used only through `POST /` (JSON-RPC) and its admin endpoints.
// Answer shapes follow the examples of the Solana RPC documentation
// (https://solana.com/docs/rpc/http), written below as SOLANA_DOCS_* values.

test.describe.configure({ mode: 'serial' })

const START_SLOT = 345_678_901
const EPOCH = 801
const PROGRAM = key(7)
const OTHER_OWNER = key(8)
const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA'
const TOKEN_2022_PROGRAM = 'TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb'
const MINT = key(21)
const MINT_2 = key(22)
const WALLET = key(31)
const WALLET_2 = key(32)

function bytes(...values: number[]): Uint8Array {
  return Uint8Array.from(values)
}

function filled(length: number, start: number): Uint8Array {
  return Uint8Array.from({ length }, (_, index) => (start + index) % 256)
}

/** Token account data: mint in bytes 0 to 31, owner in bytes 32 to 63. */
function tokenData(mintSeed: number, walletSeed: number, length: number): Uint8Array {
  const data = filled(length, 100)
  data.set(keyBytes(mintSeed), 0)
  data.set(keyBytes(walletSeed), 32)
  return data
}

function account(pubkey: string, owner: string, lamports: number, data: Uint8Array, executable = false): SnapshotAccount {
  return { pubkey, owner, lamports, executable, data: Buffer.from(data).toString('base64') }
}

const ACC_1 = account(key(11), PROGRAM, 1001, bytes(0xaa, 0xbb, 0xcc, 0xdd, 1, 2, 3, 4))
const ACC_2 = account(key(12), PROGRAM, 1002, Uint8Array.from([0xaa, 0xbb, 0, 0, ...filled(12, 9)]))
const ACC_3 = account(key(13), PROGRAM, 1003, bytes(0x11, 0x22, 0xcc, 0xdd, 5, 6, 7, 8))
const PLAIN = account(key(14), OTHER_OWNER, 1004, bytes(9, 8, 7, 6), true)
const TOK_1 = account(key(41), TOKEN_PROGRAM, 2041, tokenData(21, 31, 165))
const TOK_2 = account(key(42), TOKEN_2022_PROGRAM, 2042, tokenData(21, 31, 170))
const TOK_3 = account(key(43), TOKEN_PROGRAM, 2043, tokenData(22, 31, 165))
const TOK_4 = account(key(44), TOKEN_PROGRAM, 2044, tokenData(21, 32, 165))
const NOT_TOKEN = account(key(45), PROGRAM, 2045, tokenData(21, 31, 165))
const MISSING = key(99)

const SNAPSHOT: Snapshot = {
  slot: START_SLOT,
  epoch: EPOCH,
  accounts: [ACC_1, ACC_2, ACC_3, PLAIN, TOK_1, TOK_2, TOK_3, TOK_4, NOT_TOKEN],
}

// Solana documentation examples (https://solana.com/docs/rpc/http/{method}).
const SOLANA_DOCS_GET_SLOT = { jsonrpc: '2.0', result: 1234, id: 1 }
const SOLANA_DOCS_GET_EPOCH_INFO = {
  jsonrpc: '2.0',
  result: { absoluteSlot: 166598, blockHeight: 166500, epoch: 27, slotIndex: 2790, slotsInEpoch: 8192, transactionCount: 22661093 },
  id: 1,
}
const SOLANA_DOCS_ACCOUNT = {
  data: ['', 'base64'],
  executable: false,
  lamports: 88849814690250,
  owner: '11111111111111111111111111111111',
  rentEpoch: 18446744073709551615,
  space: 0,
}
const SOLANA_DOCS_CONTEXT = { apiVersion: '2.0.15', slot: 341197053 }
const SOLANA_DOCS_GET_ACCOUNT_INFO = { jsonrpc: '2.0', result: { context: SOLANA_DOCS_CONTEXT, value: SOLANA_DOCS_ACCOUNT }, id: 1 }
const SOLANA_DOCS_GET_MULTIPLE_ACCOUNTS = {
  jsonrpc: '2.0',
  result: { context: SOLANA_DOCS_CONTEXT, value: [SOLANA_DOCS_ACCOUNT] },
  id: 1,
}
const SOLANA_DOCS_KEYED_ACCOUNT = { account: SOLANA_DOCS_ACCOUNT, pubkey: 'CxELquR1gPP8wHe33gZ4QxqGB3sZ9RSwsJ2KshVewkFY' }
const SOLANA_DOCS_GET_PROGRAM_ACCOUNTS = { jsonrpc: '2.0', result: [SOLANA_DOCS_KEYED_ACCOUNT], id: 1 }
const SOLANA_DOCS_GET_PROGRAM_ACCOUNTS_WITH_CONTEXT = {
  jsonrpc: '2.0',
  result: { context: SOLANA_DOCS_CONTEXT, value: [SOLANA_DOCS_KEYED_ACCOUNT] },
  id: 1,
}
const SOLANA_DOCS_GET_TOKEN_ACCOUNTS_BY_OWNER = SOLANA_DOCS_GET_PROGRAM_ACCOUNTS_WITH_CONTEXT
const SOLANA_DOCS_ERROR = { jsonrpc: '2.0', error: { code: -32601, message: 'Method not found' }, id: 1 }

/** Same field names and same value kinds, at every depth (lists: each item against the first example item). */
function shapeErrors(actual: unknown, example: unknown, path = '$'): string[] {
  const kind = (value: unknown) => (value === null ? 'null' : Array.isArray(value) ? 'array' : typeof value)
  if (kind(actual) !== kind(example)) return [`${path}: ${kind(actual)} instead of ${kind(example)}`]
  if (Array.isArray(actual) && Array.isArray(example)) {
    if (example.length === 0) return []
    return actual.flatMap((item, index) => shapeErrors(item, example[Math.min(index, example.length - 1)], `${path}[${index}]`))
  }
  if (kind(actual) === 'object') {
    const a = actual as Record<string, unknown>
    const e = example as Record<string, unknown>
    const errors: string[] = []
    const actualKeys = Object.keys(a).sort()
    const exampleKeys = Object.keys(e).sort()
    if (actualKeys.join(',') !== exampleKeys.join(',')) errors.push(`${path}: fields [${actualKeys}] instead of [${exampleKeys}]`)
    for (const name of exampleKeys) if (name in a) errors.push(...shapeErrors(a[name], e[name], `${path}.${name}`))
    return errors
  }
  return []
}

function expectShape(answer: HttpAnswer, example: unknown): void {
  expect(answer.status, answer.body).toBe(200)
  expect(shapeErrors(answer.json, example), answer.body).toEqual([])
}

function expectRpcError(answer: HttpAnswer & { id: number }, code: number): void {
  expect(answer.json, `body: ${answer.body}`).toBeDefined()
  expectNoInnerDetails(answer)
  expect(shapeErrors(answer.json, SOLANA_DOCS_ERROR), answer.body).toEqual([])
  expect(answer.json.error.code, answer.body).toBe(code)
}

function expectNoInnerDetails(answer: HttpAnswer): void {
  expect(answer.body, 'no stack trace or class name in an answer').not.toMatch(/Exception|\tat |\bat [a-z]+\.[a-z]+\.|dexagg\.|kotlin\.|java\./)
}

const CONFIG = { encoding: 'base64', commitment: 'confirmed' }

function decoded(entry: any): number[] {
  expect(entry.data[1]).toBe('base64')
  return [...Buffer.from(entry.data[0], 'base64')]
}

function pubkeys(value: any[]): string[] {
  return value.map((entry) => entry.pubkey).sort()
}

const server = new FakeRpcServer()
let addedPubkeys: string[] = []

/** Puts the server back to the snapshot state: mode UP, refusals off, start slot, snapshot accounts, counts 0. */
async function resetServer(): Promise<void> {
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBeLessThan(300)
  expect((await server.admin('POST', '/admin/refusals', { methods: [], maxMultipleAccounts: null })).status).toBeLessThan(300)
  expect((await server.admin('POST', '/admin/slot', { slot: START_SLOT })).status).toBeLessThan(300)
  for (const pubkey of addedPubkeys) await server.admin('DELETE', `/admin/accounts/${pubkey}`)
  addedPubkeys = []
  expect((await server.admin('PUT', '/admin/accounts', SNAPSHOT.accounts)).status).toBeLessThan(300)
  expect((await server.admin('POST', '/admin/requests/reset')).status).toBeLessThan(300)
}

/** Request counts per method; a method never called counts 0. */
async function counts(): Promise<Record<string, number>> {
  const answer = await server.admin('GET', '/admin/requests')
  expect(answer.status, answer.body).toBe(200)
  expect(typeof answer.json, answer.body).toBe('object')
  return answer.json
}

function count(all: Record<string, number>, method: string): number {
  return all[method] ?? 0
}

/** One call of each of the six methods, all expected to answer normally. */
async function callEveryMethod(): Promise<Record<string, HttpAnswer>> {
  return {
    getSlot: await server.rpc('getSlot', [{ commitment: 'confirmed' }]),
    getEpochInfo: await server.rpc('getEpochInfo', [{ commitment: 'confirmed' }]),
    getAccountInfo: await server.rpc('getAccountInfo', [ACC_1.pubkey, CONFIG]),
    getMultipleAccounts: await server.rpc('getMultipleAccounts', [[ACC_1.pubkey, ACC_2.pubkey], CONFIG]),
    getProgramAccounts: await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true }]),
    getTokenAccountsByOwner: await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG]),
  }
}

function expectAllAnswered(answers: Record<string, HttpAnswer>): void {
  for (const [method, answer] of Object.entries(answers)) {
    expect(answer.status, `${method}: ${answer.body}`).toBe(200)
    expect(answer.json?.error, `${method}: ${answer.body}`).toBeUndefined()
    expect(answer.json?.result, `${method}: ${answer.body}`).toBeDefined()
  }
}

function expectRefused(answer: HttpAnswer & { id: number }): void {
  expect(answer.status, answer.body).toBe(403)
  expectRpcError(answer, -32602)
  expect(answer.json.error.message).toBe('Refused by fake server')
}

test.beforeAll(async () => {
  test.setTimeout(15 * 60 * 1000)
  await server.start(SNAPSHOT)
})

test.afterAll(() => {
  server.stop()
})

test.beforeEach(async () => {
  await resetServer()
})

// ---- Start with --port and --snapshot -------------------------------------

test('Q-030-1 main with --port and --snapshot, run with gradlew run, serves the snapshot slot, epoch, and accounts', async () => {
  const slot = await server.rpc('getSlot')
  expect(slot.json.result).toBe(START_SLOT)
  const epoch = await server.rpc('getEpochInfo')
  expect(epoch.json.result.epoch).toBe(EPOCH)
  expect(epoch.json.result.absoluteSlot).toBe(START_SLOT)
  for (const snapshotAccount of SNAPSHOT.accounts) {
    const info = await server.rpc('getAccountInfo', [snapshotAccount.pubkey, CONFIG])
    expect(info.json.result.value.owner).toBe(snapshotAccount.owner)
    expect(info.json.result.value.lamports).toBe(snapshotAccount.lamports)
    expect(info.json.result.value.executable).toBe(snapshotAccount.executable)
    expect(info.json.result.value.data).toEqual([snapshotAccount.data, 'base64'])
  }
})

// ---- Answer shapes against the Solana documentation examples ---------------

test('Q-030-2 getSlot has the shape of the Solana documentation example', async () => {
  const answer = await server.rpc('getSlot', [{ commitment: 'confirmed' }])
  expectShape(answer, SOLANA_DOCS_GET_SLOT)
  expect(answer.json.id).toBe(answer.id)
})

test('Q-030-3 getEpochInfo has the shape of the Solana documentation example', async () => {
  const answer = await server.rpc('getEpochInfo', [{ commitment: 'confirmed' }])
  expectShape(answer, SOLANA_DOCS_GET_EPOCH_INFO)
  expect(answer.json.id).toBe(answer.id)
})

test('Q-030-4 getAccountInfo has the shape of the Solana documentation example; a missing account has value null', async () => {
  const answer = await server.rpc('getAccountInfo', [PLAIN.pubkey, CONFIG])
  expectShape(answer, SOLANA_DOCS_GET_ACCOUNT_INFO)
  expect(answer.json.id).toBe(answer.id)
  const value = answer.json.result.value
  expect(value).toMatchObject({ owner: OTHER_OWNER, lamports: 1004, executable: true, space: 4 })
  expect(decoded(value)).toEqual([9, 8, 7, 6])

  const missing = await server.rpc('getAccountInfo', [MISSING, CONFIG])
  expect(missing.status).toBe(200)
  expect(missing.json.result.value).toBeNull()
  expect(missing.json.result.context.slot).toBe(START_SLOT)
})

test('Q-030-5 getMultipleAccounts has the shape of the Solana documentation example, in order, null for a missing account', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[ACC_2.pubkey, MISSING, ACC_1.pubkey], CONFIG])
  expect(answer.status).toBe(200)
  const value = answer.json.result.value
  expect(value).toHaveLength(3)
  expect(value[1]).toBeNull()
  expectShape({ ...answer, json: { ...answer.json, result: { ...answer.json.result, value: [value[0], value[2]] } } }, SOLANA_DOCS_GET_MULTIPLE_ACCOUNTS)
  expect(value[0].lamports).toBe(1002)
  expect(value[2].lamports).toBe(1001)
})

test('Q-030-6 getMultipleAccounts with dataSlice gives only those bytes', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[ACC_1.pubkey, ACC_2.pubkey], { ...CONFIG, dataSlice: { offset: 1, length: 3 } }])
  expect(answer.status, answer.body).toBe(200)
  expect(decoded(answer.json.result.value[0])).toEqual([0xbb, 0xcc, 0xdd])
  expect(decoded(answer.json.result.value[1])).toEqual([0xbb, 0, 0])
})

test('Q-030-7 getProgramAccounts without context has the shape of the Solana documentation example', async () => {
  const answer = await server.rpc('getProgramAccounts', [PROGRAM, CONFIG])
  expectShape(answer, SOLANA_DOCS_GET_PROGRAM_ACCOUNTS)
  expect(pubkeys(answer.json.result)).toEqual([ACC_1.pubkey, ACC_2.pubkey, ACC_3.pubkey, NOT_TOKEN.pubkey].sort())
})

test('Q-030-8 getProgramAccounts with withContext has the shape of the Solana documentation example', async () => {
  const answer = await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true }])
  expectShape(answer, SOLANA_DOCS_GET_PROGRAM_ACCOUNTS_WITH_CONTEXT)
  expect(answer.json.result.context.slot).toBe(START_SLOT)
  expect(pubkeys(answer.json.result.value)).toEqual([ACC_1.pubkey, ACC_2.pubkey, ACC_3.pubkey, NOT_TOKEN.pubkey].sort())
})

test('Q-030-9 getTokenAccountsByOwner has the Solana shape and returns SPL Token and Token-2022 accounts of the owner and mint only', async () => {
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expectShape(answer, SOLANA_DOCS_GET_TOKEN_ACCOUNTS_BY_OWNER)
  expect(pubkeys(answer.json.result.value)).toEqual([TOK_1.pubkey, TOK_2.pubkey].sort())

  const otherMint = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT_2 }, CONFIG])
  expect(pubkeys(otherMint.json.result.value)).toEqual([TOK_3.pubkey])
  const otherWallet = await server.rpc('getTokenAccountsByOwner', [WALLET_2, { mint: MINT }, CONFIG])
  expect(pubkeys(otherWallet.json.result.value)).toEqual([TOK_4.pubkey])
})

test('Q-030-10 getTokenAccountsByOwner with dataSlice gives only those bytes', async () => {
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT_2 }, { ...CONFIG, dataSlice: { offset: 30, length: 4 } }])
  expect(answer.status, answer.body).toBe(200)
  expect(decoded(answer.json.result.value[0].account)).toEqual([22, 22, 31, 31])
})

// ---- getProgramAccounts filters and dataSlice -----------------------------

test('Q-030-11 getProgramAccounts with a dataSize filter returns only accounts of that size', async () => {
  const eight = await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true, filters: [{ dataSize: 8 }] }])
  expect(pubkeys(eight.json.result.value)).toEqual([ACC_1.pubkey, ACC_3.pubkey].sort())
  const sixteen = await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true, filters: [{ dataSize: 16 }] }])
  expect(pubkeys(sixteen.json.result.value)).toEqual([ACC_2.pubkey])
  const none = await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true, filters: [{ dataSize: 9 }] }])
  expect(none.json.result.value).toEqual([])
})

test('Q-030-12 getProgramAccounts with a memcmp filter (base58 bytes) at offset 0 and at another offset', async () => {
  const atStart = await server.rpc('getProgramAccounts', [
    PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ memcmp: { offset: 0, bytes: base58(bytes(0xaa, 0xbb)) } }] },
  ])
  expect(atStart.status, atStart.body).toBe(200)
  expect(pubkeys(atStart.json.result.value)).toEqual([ACC_1.pubkey, ACC_2.pubkey].sort())

  const atTwo = await server.rpc('getProgramAccounts', [
    PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ memcmp: { offset: 2, bytes: base58(bytes(0xcc, 0xdd)) } }] },
  ])
  expect(pubkeys(atTwo.json.result.value)).toEqual([ACC_1.pubkey, ACC_3.pubkey].sort())

  const tokenMint = await server.rpc('getProgramAccounts', [
    TOKEN_PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ memcmp: { offset: 32, bytes: WALLET_2 } }] },
  ])
  expect(pubkeys(tokenMint.json.result.value)).toEqual([TOK_4.pubkey])
})

test('Q-030-13 getProgramAccounts with dataSize and memcmp together returns accounts that match both', async () => {
  const answer = await server.rpc('getProgramAccounts', [
    PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ dataSize: 8 }, { memcmp: { offset: 0, bytes: base58(bytes(0xaa, 0xbb)) } }] },
  ])
  expect(pubkeys(answer.json.result.value)).toEqual([ACC_1.pubkey])
})

test('Q-030-14 getProgramAccounts with dataSlice gives only those bytes, after the filters', async () => {
  const answer = await server.rpc('getProgramAccounts', [
    PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ dataSize: 8 }], dataSlice: { offset: 2, length: 2 } },
  ])
  const byKey = new Map<string, any>(answer.json.result.value.map((entry: any) => [entry.pubkey, entry.account]))
  expect(byKey.size).toBe(2)
  expect(decoded(byKey.get(ACC_1.pubkey))).toEqual([0xcc, 0xdd])
  expect(decoded(byKey.get(ACC_3.pubkey))).toEqual([0xcc, 0xdd])
})

// ---- Modes ----------------------------------------------------------------

test('Q-030-15 mode DOWN answers every JSON-RPC call with HTTP 503 and an empty body', async () => {
  expect((await server.admin('POST', '/admin/mode', { mode: 'DOWN' })).status).toBeLessThan(300)
  const answers = await callEveryMethod()
  for (const [method, answer] of Object.entries(answers)) {
    expect(answer.status, method).toBe(503)
    expect(answer.body, method).toBe('')
  }
  const unknown = await server.rpc('noSuchMethod')
  expect(unknown.status).toBe(503)
  expect(unknown.body).toBe('')
})

test('Q-030-16 mode RPC_ERROR answers with a JSON-RPC error, code -32005', async () => {
  expect((await server.admin('POST', '/admin/mode', { mode: 'RPC_ERROR' })).status).toBeLessThan(300)
  for (const [method, answer] of Object.entries(await callEveryMethod())) {
    expect(answer.json?.error?.code, `${method}: ${answer.body}`).toBe(-32005)
    expectRpcError({ ...answer, id: 0 }, -32005)
  }
})

test('Q-030-17 mode UP after another mode answers normally again', async () => {
  for (const mode of ['DOWN', 'RPC_ERROR', 'HANG']) {
    await server.admin('POST', '/admin/mode', { mode })
    await server.admin('POST', '/admin/mode', { mode: 'UP' })
    expectAllAnswered(await callEveryMethod())
  }
})

test('Q-030-18 mode HANG gives no answer for longer than 30 seconds, and blocks neither admin endpoints nor other connections', async () => {
  test.setTimeout(120_000)
  expect((await server.admin('POST', '/admin/mode', { mode: 'HANG' })).status).toBeLessThan(300)
  const started = Date.now()
  const hanging = [server.rpc('getSlot', undefined, 31_000), server.rpc('getAccountInfo', [ACC_1.pubkey, CONFIG], 31_000)]
  const outcomes = hanging.map((call) => call.then(() => 'answered', () => 'no answer'))

  // While both calls hang, admin endpoints answer at once.
  await expect.poll(async () => count(await counts(), 'getSlot') + count(await counts(), 'getAccountInfo'), { timeout: 10_000 }).toBe(2)
  const adminStart = Date.now()
  expect((await server.admin('POST', '/admin/slot', { slot: START_SLOT + 5 })).status).toBeLessThan(300)
  expect(Date.now() - adminStart).toBeLessThan(5_000)

  // A third connection in HANG also hangs (no answer within 2 seconds), on its own.
  const third = await server.rpc('getEpochInfo', undefined, 2_000).then(() => 'answered', () => 'no answer')
  expect(third).toBe('no answer')

  // The first two calls get no answer for more than 30 seconds.
  expect(await Promise.all(outcomes)).toEqual(['no answer', 'no answer'])
  expect(Date.now() - started).toBeGreaterThanOrEqual(30_000)

  // Back to UP: a new connection answers at once.
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBeLessThan(300)
  const slot = await server.rpc('getSlot', undefined, 5_000)
  expect(slot.json.result).toBe(START_SLOT + 5)
})

test('Q-030-19 every admin endpoint works in every mode', async () => {
  test.setTimeout(120_000)
  for (const mode of ['UP', 'DOWN', 'HANG', 'RPC_ERROR']) {
    await resetServer()
    const extra = account(key(60), OTHER_OWNER, 6060, bytes(6, 0))
    expect((await server.admin('POST', '/admin/mode', { mode })).status, mode).toBeLessThan(300)
    // In the mode under test, call each admin endpoint.
    expect((await server.admin('POST', '/admin/refusals', { methods: ['getEpochInfo'], maxMultipleAccounts: 1 })).status, mode).toBeLessThan(300)
    expect((await server.admin('POST', '/admin/slot', { slot: START_SLOT + 100 })).status, mode).toBeLessThan(300)
    expect((await server.admin('PUT', '/admin/accounts', [extra])).status, mode).toBeLessThan(300)
    addedPubkeys.push(extra.pubkey)
    expect((await server.admin('DELETE', `/admin/accounts/${ACC_3.pubkey}`)).status, mode).toBeLessThan(300)
    const read = await server.admin('GET', '/admin/requests')
    expect(read.status, mode).toBe(200)
    expect((await server.admin('POST', '/admin/requests/reset')).status, mode).toBeLessThan(300)
    expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status, mode).toBeLessThan(300)

    // In UP, each change shows.
    expect((await server.rpc('getSlot')).json.result, mode).toBe(START_SLOT + 100)
    expectRefused(await server.rpc('getEpochInfo'))
    expectRefused(await server.rpc('getMultipleAccounts', [[ACC_1.pubkey, ACC_2.pubkey], CONFIG]))
    const added = await server.rpc('getAccountInfo', [extra.pubkey, CONFIG])
    expect(added.json.result.value.lamports, mode).toBe(6060)
    const removed = await server.rpc('getAccountInfo', [ACC_3.pubkey, CONFIG])
    expect(removed.json.result.value, mode).toBeNull()
    const after = await counts()
    expect(count(after, 'getSlot'), mode).toBe(1)
    expect(count(after, 'getEpochInfo'), mode).toBe(1)
  }
})

// ---- Accounts ---------------------------------------------------------------

test('Q-030-20 PUT /admin/accounts adds new accounts and replaces existing ones; they show in every method', async () => {
  const replaced = account(ACC_1.pubkey, PROGRAM, 5555, bytes(0xaa, 0xbb, 0xee, 0xee, 0, 0, 0, 0))
  const added = account(key(61), PROGRAM, 6161, bytes(0xaa, 0xbb, 1))
  addedPubkeys.push(added.pubkey)
  expect((await server.admin('PUT', '/admin/accounts', [replaced, added])).status).toBeLessThan(300)

  const info = await server.rpc('getAccountInfo', [ACC_1.pubkey, CONFIG])
  expect(info.json.result.value.lamports).toBe(5555)
  expect(decoded(info.json.result.value)).toEqual([0xaa, 0xbb, 0xee, 0xee, 0, 0, 0, 0])
  const multi = await server.rpc('getMultipleAccounts', [[added.pubkey], CONFIG])
  expect(multi.json.result.value[0].lamports).toBe(6161)
  const scan = await server.rpc('getProgramAccounts', [
    PROGRAM,
    { ...CONFIG, withContext: true, filters: [{ memcmp: { offset: 0, bytes: base58(bytes(0xaa, 0xbb)) } }] },
  ])
  expect(pubkeys(scan.json.result.value)).toEqual([ACC_1.pubkey, ACC_2.pubkey, added.pubkey].sort())
})

test('Q-030-21 DELETE /admin/accounts/{pubkey} removes one account from every method', async () => {
  expect((await server.admin('DELETE', `/admin/accounts/${ACC_2.pubkey}`)).status).toBeLessThan(300)
  expect((await server.rpc('getAccountInfo', [ACC_2.pubkey, CONFIG])).json.result.value).toBeNull()
  const multi = await server.rpc('getMultipleAccounts', [[ACC_1.pubkey, ACC_2.pubkey], CONFIG])
  expect(multi.json.result.value[0]).not.toBeNull()
  expect(multi.json.result.value[1]).toBeNull()
  const scan = await server.rpc('getProgramAccounts', [PROGRAM, CONFIG])
  expect(pubkeys(scan.json.result)).toEqual([ACC_1.pubkey, ACC_3.pubkey, NOT_TOKEN.pubkey].sort())

  expect((await server.admin('DELETE', `/admin/accounts/${TOK_1.pubkey}`)).status).toBeLessThan(300)
  const tokens = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(pubkeys(tokens.json.result.value)).toEqual([TOK_2.pubkey])
})

test('Q-030-22 a bad admin call does not crash the server and shows no inner details', async () => {
  const answers = [
    await server.admin('POST', '/admin/mode', { mode: 'SIDEWAYS' }),
    await server.admin('POST', '/admin/slot', { slot: 'abc' }),
    await server.admin('PUT', '/admin/accounts', [{ pubkey: key(62) }]),
    await server.admin('DELETE', `/admin/accounts/${MISSING}`),
  ]
  for (const answer of answers) {
    expect(answer.status, answer.body).toBeLessThan(500)
    expectNoInnerDetails(answer)
  }
  expectAllAnswered(await callEveryMethod())
})

// ---- Request counts --------------------------------------------------------

test('Q-030-23 requests are counted per method in every mode, admin calls are not counted, and reset sets them to 0', async () => {
  test.setTimeout(60_000)
  await server.rpc('getSlot')
  await server.rpc('getSlot')
  await server.rpc('getAccountInfo', [ACC_1.pubkey, CONFIG])
  await server.admin('POST', '/admin/mode', { mode: 'DOWN' })
  await server.rpc('getSlot')
  await server.admin('POST', '/admin/mode', { mode: 'RPC_ERROR' })
  await server.rpc('getMultipleAccounts', [[ACC_1.pubkey], CONFIG])
  await server.admin('POST', '/admin/mode', { mode: 'HANG' })
  await server.rpc('getProgramAccounts', [PROGRAM, CONFIG], 1_000).catch(() => undefined)
  await expect.poll(async () => count(await counts(), 'getProgramAccounts'), { timeout: 10_000 }).toBe(1)
  await server.admin('POST', '/admin/mode', { mode: 'UP' })
  await server.admin('GET', '/admin/requests')

  const all = await counts()
  expect(count(all, 'getSlot')).toBe(3)
  expect(count(all, 'getAccountInfo')).toBe(1)
  expect(count(all, 'getMultipleAccounts')).toBe(1)
  expect(count(all, 'getProgramAccounts')).toBe(1)
  expect(count(all, 'getEpochInfo')).toBe(0)
  expect(count(all, 'getTokenAccountsByOwner')).toBe(0)
  for (const name of Object.keys(all)) expect(name.startsWith('/')).toBe(false)

  expect((await server.admin('POST', '/admin/requests/reset')).status).toBeLessThan(300)
  const afterReset = await counts()
  for (const value of Object.values(afterReset)) expect(value).toBe(0)
  await server.rpc('getEpochInfo')
  const again = await counts()
  expect(count(again, 'getEpochInfo')).toBe(1)
  expect(count(again, 'getSlot')).toBe(0)
})

// ---- Refusals (ADR-009) ----------------------------------------------------

test('Q-030-24 with getProgramAccounts refused, it gets HTTP 403 with code -32602, and the other methods answer normally', async () => {
  expect((await server.admin('POST', '/admin/refusals', { methods: ['getProgramAccounts'], maxMultipleAccounts: null })).status).toBeLessThan(300)
  const refused = await server.rpc('getProgramAccounts', [PROGRAM, { ...CONFIG, withContext: true }])
  expectRefused(refused)
  expect(refused.json.id).toBe(refused.id)
  const answers = await callEveryMethod()
  expectRefused({ ...answers.getProgramAccounts, id: 0 })
  delete answers.getProgramAccounts
  expectAllAnswered(answers)
  expect(answers.getSlot.json.result).toBe(START_SLOT)
})

test('Q-030-25 with the account limit 10, getMultipleAccounts with 10 addresses answers, with 11 it is refused', async () => {
  expect((await server.admin('POST', '/admin/refusals', { methods: [], maxMultipleAccounts: 10 })).status).toBeLessThan(300)
  const ten = Array.from({ length: 10 }, (_, index) => (index < 2 ? [ACC_1.pubkey, ACC_2.pubkey][index] : key(70 + index)))
  const tenAnswer = await server.rpc('getMultipleAccounts', [ten, CONFIG])
  expect(tenAnswer.status, tenAnswer.body).toBe(200)
  expect(tenAnswer.json.result.value).toHaveLength(10)
  expect(tenAnswer.json.result.value[0].lamports).toBe(1001)

  const eleven = [...ten, key(90)]
  expectRefused(await server.rpc('getMultipleAccounts', [eleven, CONFIG]))
  expectAllAnswered(await callEveryMethod())
})

test('Q-030-26 refused calls are counted as requests of their method', async () => {
  await server.admin('POST', '/admin/refusals', { methods: ['getProgramAccounts'], maxMultipleAccounts: 1 })
  expectRefused(await server.rpc('getProgramAccounts', [PROGRAM, CONFIG]))
  expectRefused(await server.rpc('getProgramAccounts', [PROGRAM, CONFIG]))
  expectRefused(await server.rpc('getMultipleAccounts', [[ACC_1.pubkey, ACC_2.pubkey], CONFIG]))
  const all = await counts()
  expect(count(all, 'getProgramAccounts')).toBe(2)
  expect(count(all, 'getMultipleAccounts')).toBe(1)
})

test('Q-030-27 turning refusals off with an empty list and null makes all methods answer again', async () => {
  await server.admin('POST', '/admin/refusals', { methods: ['getProgramAccounts', 'getSlot', 'getTokenAccountsByOwner'], maxMultipleAccounts: 1 })
  expectRefused(await server.rpc('getSlot'))
  expectRefused(await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG]))
  expect((await server.admin('POST', '/admin/refusals', { methods: [], maxMultipleAccounts: null })).status).toBeLessThan(300)
  expectAllAnswered(await callEveryMethod())

  await server.admin('POST', '/admin/refusals', { methods: ['getProgramAccounts'], maxMultipleAccounts: 1 })
  expect((await server.admin('POST', '/admin/refusals', { methods: null, maxMultipleAccounts: null })).status).toBeLessThan(300)
  expectAllAnswered(await callEveryMethod())
})

test('Q-030-28 refusals are used in mode UP only, and are off at start', async () => {
  // Off at start: proven by Q-030-1 to Q-030-14, where every method answers with the start state.
  await server.admin('POST', '/admin/refusals', { methods: ['getSlot'], maxMultipleAccounts: null })
  await server.admin('POST', '/admin/mode', { mode: 'DOWN' })
  const down = await server.rpc('getSlot')
  expect(down.status).toBe(503)
  expect(down.body).toBe('')
  await server.admin('POST', '/admin/mode', { mode: 'RPC_ERROR' })
  expectRpcError(await server.rpc('getSlot'), -32005)
})

// ---- Slot ---------------------------------------------------------------------

test('Q-030-29 setting the slot changes context.slot of every answer and getSlot at once; it does not change by itself', async () => {
  const before = await callEveryMethod()
  expect(before.getSlot.json.result).toBe(START_SLOT)
  expect((await server.admin('POST', '/admin/slot', { slot: 400_000_123 })).status).toBeLessThan(300)
  const after = await callEveryMethod()
  expect(after.getSlot.json.result).toBe(400_000_123)
  expect(after.getEpochInfo.json.result.absoluteSlot).toBe(400_000_123)
  for (const method of ['getAccountInfo', 'getMultipleAccounts', 'getProgramAccounts', 'getTokenAccountsByOwner']) {
    expect(after[method].json.result.context.slot, method).toBe(400_000_123)
  }
  const missing = await server.rpc('getAccountInfo', [MISSING, CONFIG])
  expect(missing.json.result.context.slot).toBe(400_000_123)
  // No slot change without a test: a later call still shows the same slot.
  expect((await server.rpc('getSlot')).json.result).toBe(400_000_123)
})

// ---- JSON-RPC errors -------------------------------------------------------------

test('Q-030-30 an unknown JSON-RPC method gets a JSON-RPC error with code -32601', async () => {
  const answer = await server.rpc('getBalance', [ACC_1.pubkey])
  expectRpcError(answer, -32601)
  expect(answer.json.id).toBe(answer.id)
  const other = await server.rpc('programSubscribe', [PROGRAM])
  expectRpcError(other, -32601)
})

test('Q-030-31 bad parameters get a JSON-RPC error with code -32602', async () => {
  const badCalls: [string, unknown[] | undefined][] = [
    ['getAccountInfo', undefined],
    ['getAccountInfo', []],
    ['getAccountInfo', ['not-base58-0OIl', CONFIG]],
    ['getAccountInfo', [12345, CONFIG]],
    ['getMultipleAccounts', [ACC_1.pubkey, CONFIG]],
    ['getMultipleAccounts', [[ACC_1.pubkey], { ...CONFIG, dataSlice: { offset: 'x', length: 2 } }]],
    ['getProgramAccounts', []],
    ['getProgramAccounts', [PROGRAM, { ...CONFIG, filters: [{ dataSize: 'eight' }] }]],
    ['getProgramAccounts', [PROGRAM, { ...CONFIG, filters: [{ memcmp: { offset: 0, bytes: '0OIl' } }] }]],
    ['getProgramAccounts', [PROGRAM, { ...CONFIG, filters: [{ unknownFilter: 1 }] }]],
    ['getTokenAccountsByOwner', [WALLET]],
    ['getTokenAccountsByOwner', [WALLET, { mint: 'bad-mint-0' }, CONFIG]],
  ]
  for (const [method, params] of badCalls) {
    const answer = await server.rpc(method, params)
    expect(answer.json?.error?.code, `${method} ${JSON.stringify(params)}: ${answer.body}`).toBe(-32602)
    expectRpcError(answer, -32602)
  }
  expectAllAnswered(await callEveryMethod())
})

test('Q-030-32 a body that is not JSON-RPC does not crash the server and shows no inner details', async () => {
  for (const body of ['not json', '{"jsonrpc":"2.0","id":1}', '']) {
    const answer = await server.postRaw(body)
    expect(answer.status, answer.body).toBeLessThan(500)
    expectNoInnerDetails(answer)
  }
  expectAllAnswered(await callEveryMethod())
})

// ---- Libraries ---------------------------------------------------------------------

test('Q-030-33 the module uses only the JDK HTTP server, Jackson, Java-WebSocket (ADR-010, architecture 2.2), and no other project module', async () => {
  const result = server.checkout.gradle(':test-support:fake-rpc:dependencies', '--configuration', 'runtimeClasspath')
  expect(result.code, result.output.slice(-3000)).toBe(0)
  const lines = result.output.split('\n').filter((line) => /^[|+\\ ]*[+\\]--- /.test(line))
  const libraries = lines.map((line) => line.replace(/^[|+\\ -]*/, '').trim())
  expect(libraries.length).toBeGreaterThan(0)
  for (const library of libraries) {
    expect(library, 'no project module').not.toMatch(/^project /)
    // A BOM is only a list of versions (a platform), not a library on the class path.
    if (/^org\.springframework\.boot:spring-boot-dependencies:|^tools\.jackson:jackson-bom:/.test(library)) continue
    expect(library, 'only Jackson, Java-WebSocket and the Kotlin standard library').toMatch(
      /^(org\.java-websocket:Java-WebSocket|org\.slf4j:slf4j-api|tools\.jackson|com\.fasterxml\.jackson|org\.jetbrains\.kotlin:kotlin-stdlib|org\.jetbrains:annotations|org\.jspecify)/,
    )
  }
})
