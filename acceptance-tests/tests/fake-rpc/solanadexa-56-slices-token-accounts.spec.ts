import { expect, test } from '@playwright/test'
import { FakeRpcServer, HttpAnswer, key, keyBytes, Snapshot, SnapshotAccount } from './fake-rpc-server'

// QA acceptance tests for SOLANADEXA-56: dataSlice on getMultipleAccounts and
// getTokenAccountsByOwner of the fake Solana RPC server (architecture.md 4.4,
// ADR-011). The server is started from the outside with
// `./gradlew :test-support:fake-rpc:run` and used only through `POST /` and its
// admin endpoints. Criteria (technical): shapes match the Solana documentation;
// a refused method set with getTokenAccountsByOwner gives HTTP 403, code -32602.

test.describe.configure({ mode: 'serial' })

const START_SLOT = 500_000_111
const TOKEN_PROGRAM = 'TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA'
const TOKEN_2022_PROGRAM = 'TokenzQdBNbLqP5VEhdkAS6EPFLC1PHnBqCXEpPxuEb'
const OTHER_PROGRAM = key(7)
const MINT = key(21)
const MINT_2 = key(22)
const WALLET = key(31)
const WALLET_2 = key(32)
const CONFIG = { encoding: 'base64', commitment: 'confirmed' }

function filled(length: number, start: number): Uint8Array {
  return Uint8Array.from({ length }, (_, index) => (start + index) % 256)
}

function tokenData(mintSeed: number, walletSeed: number, length: number): Uint8Array {
  const data = filled(length, 100)
  data.set(keyBytes(mintSeed), 0)
  data.set(keyBytes(walletSeed), 32)
  return data
}

function account(pubkey: string, owner: string, lamports: number, data: Uint8Array): SnapshotAccount {
  return { pubkey, owner, lamports, executable: false, data: Buffer.from(data).toString('base64') }
}

const SHORT = account(key(11), OTHER_PROGRAM, 1001, Uint8Array.from([10, 11, 12, 13, 14, 15, 16, 17, 18, 19]))
const LONG = account(key(12), OTHER_PROGRAM, 1002, filled(300, 0))
const EMPTY = account(key(13), OTHER_PROGRAM, 1003, new Uint8Array(0))
const TOK_1 = account(key(41), TOKEN_PROGRAM, 2041, tokenData(21, 31, 165))
const TOK_2 = account(key(42), TOKEN_2022_PROGRAM, 2042, tokenData(21, 31, 170))
const TOK_OTHER_MINT = account(key(43), TOKEN_PROGRAM, 2043, tokenData(22, 31, 165))
const TOK_OTHER_OWNER = account(key(44), TOKEN_PROGRAM, 2044, tokenData(21, 32, 165))
const TOK_WRONG_PROGRAM = account(key(45), OTHER_PROGRAM, 2045, tokenData(21, 31, 165))
const TOK_TOO_SHORT = account(key(46), TOKEN_PROGRAM, 2046, tokenData(21, 31, 64).slice(0, 63))
const TOK_64 = account(key(47), TOKEN_PROGRAM, 2047, tokenData(21, 31, 64))

const SNAPSHOT: Snapshot = {
  slot: START_SLOT,
  epoch: 900,
  accounts: [SHORT, LONG, EMPTY, TOK_1, TOK_2, TOK_OTHER_MINT, TOK_OTHER_OWNER, TOK_WRONG_PROGRAM, TOK_TOO_SHORT, TOK_64],
}

const server = new FakeRpcServer()

function bytesOf(entry: any): number[] {
  expect(entry.data[1]).toBe('base64')
  return [...Buffer.from(entry.data[0], 'base64')]
}

function pubkeys(value: any[]): string[] {
  return value.map((entry) => entry.pubkey).sort()
}

function expectNoInnerDetails(answer: HttpAnswer): void {
  expect(answer.body).not.toMatch(/Exception|\tat |\bat [a-z]+\.[a-z]+\.|dexagg\.|kotlin\.|java\./)
}

async function counts(): Promise<Record<string, number>> {
  const answer = await server.admin('GET', '/admin/requests')
  expect(answer.status, answer.body).toBe(200)
  return answer.json
}

async function setRefusals(methods: string[], max: number | null = null): Promise<void> {
  expect((await server.admin('POST', '/admin/refusals', { methods, maxMultipleAccounts: max })).status).toBeLessThan(300)
}

test.beforeAll(async () => {
  test.setTimeout(15 * 60 * 1000)
  await server.start(SNAPSHOT)
})

test.afterAll(() => {
  server.stop()
})

test.beforeEach(async () => {
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBeLessThan(300)
  await setRefusals([], null)
  expect((await server.admin('POST', '/admin/requests/reset')).status).toBeLessThan(300)
})

// ---- getMultipleAccounts with dataSlice ------------------------------------

test('Q-056-1 getMultipleAccounts dataSlice gives the bytes offset..offset+length of each account, in the request order', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[LONG.pubkey, SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 2, length: 5 } }])
  expect(answer.status, answer.body).toBe(200)
  expect(answer.json.result.context.slot).toBe(START_SLOT)
  const [first, second] = answer.json.result.value
  expect(bytesOf(first)).toEqual([2, 3, 4, 5, 6])
  expect(bytesOf(second)).toEqual([12, 13, 14, 15, 16])
  // The other fields are not changed by the slice.
  expect(first.lamports).toBe(1002)
  expect(first.owner).toBe(OTHER_PROGRAM)
  expect(first.executable).toBe(false)
})

test('Q-056-2 getMultipleAccounts dataSlice gives fewer bytes when the account is shorter than offset+length', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 7, length: 100 } }])
  expect(answer.status, answer.body).toBe(200)
  expect(bytesOf(answer.json.result.value[0])).toEqual([17, 18, 19])
})

test('Q-056-3 getMultipleAccounts dataSlice edge: slice that ends exactly at the end gives all; one more byte asked gives the same', async () => {
  const exact = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 0, length: 10 } }])
  const more = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 0, length: 11 } }])
  expect(bytesOf(exact.json.result.value[0])).toEqual([10, 11, 12, 13, 14, 15, 16, 17, 18, 19])
  expect(bytesOf(more.json.result.value[0])).toEqual([10, 11, 12, 13, 14, 15, 16, 17, 18, 19])
  const last = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 9, length: 1 } }])
  expect(bytesOf(last.json.result.value[0])).toEqual([19])
})

test('Q-056-4 getMultipleAccounts dataSlice with offset at or past the end gives empty data, and an empty account stays empty', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[SHORT.pubkey, SHORT.pubkey, EMPTY.pubkey], { ...CONFIG, dataSlice: { offset: 10, length: 4 } }])
  expect(answer.status, answer.body).toBe(200)
  for (const entry of answer.json.result.value) expect(bytesOf(entry)).toEqual([])
  const past = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 500, length: 4 } }])
  expect(past.status, past.body).toBe(200)
  expect(bytesOf(past.json.result.value[0])).toEqual([])
})

test('Q-056-5 getMultipleAccounts dataSlice keeps null for a missing account and slices the others', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[SHORT.pubkey, key(99), LONG.pubkey], { ...CONFIG, dataSlice: { offset: 1, length: 2 } }])
  expect(answer.status, answer.body).toBe(200)
  const value = answer.json.result.value
  expect(value).toHaveLength(3)
  expect(bytesOf(value[0])).toEqual([11, 12])
  expect(value[1]).toBeNull()
  expect(bytesOf(value[2])).toEqual([1, 2])
})

test('Q-056-6 getMultipleAccounts without dataSlice gives the whole data', async () => {
  const answer = await server.rpc('getMultipleAccounts', [[LONG.pubkey], CONFIG])
  expect(bytesOf(answer.json.result.value[0])).toEqual([...filled(300, 0)])
})

test('Q-056-7 getMultipleAccounts dataSlice with a bad offset or length gets a JSON-RPC error and no crash', async () => {
  for (const dataSlice of [{ offset: 'x', length: 2 }, { offset: 0 }, { length: 2 }, 'all']) {
    const answer = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice }])
    expect(answer.json?.error?.code, `${JSON.stringify(dataSlice)}: ${answer.body}`).toBe(-32602)
    expectNoInnerDetails(answer)
  }
  const ok = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], CONFIG])
  expect(ok.status).toBe(200)
})

// ---- getTokenAccountsByOwner ------------------------------------------------

test('Q-056-8 getTokenAccountsByOwner returns only SPL Token and Token-2022 accounts with the mint at 0..31 and the owner at 32..63', async () => {
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(answer.status, answer.body).toBe(200)
  expect(answer.json.result.context.slot).toBe(START_SLOT)
  expect(Object.keys(answer.json.result).sort()).toEqual(['context', 'value'])
  expect(pubkeys(answer.json.result.value)).toEqual([TOK_1.pubkey, TOK_2.pubkey, TOK_64.pubkey].sort())
  for (const entry of answer.json.result.value) {
    expect(Object.keys(entry).sort()).toEqual(['account', 'pubkey'])
    expect(Object.keys(entry.account).sort()).toEqual(['data', 'executable', 'lamports', 'owner', 'rentEpoch', 'space'])
    expect([TOKEN_PROGRAM, TOKEN_2022_PROGRAM]).toContain(entry.account.owner)
    expect(entry.account.space).toBe(bytesOf(entry.account).length)
  }
})

test('Q-056-9 getTokenAccountsByOwner gives an empty list for an unknown owner, an unknown mint, and a mint swapped with the owner', async () => {
  for (const [owner, mint] of [[key(77), MINT], [WALLET, key(78)], [MINT, WALLET]]) {
    const answer = await server.rpc('getTokenAccountsByOwner', [owner, { mint }, CONFIG])
    expect(answer.status, answer.body).toBe(200)
    expect(answer.json.result.value).toEqual([])
    expect(answer.json.result.context.slot).toBe(START_SLOT)
  }
})

test('Q-056-10 getTokenAccountsByOwner does not return an account of another owner, another mint, or a non-token program', async () => {
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  const found = pubkeys(answer.json.result.value)
  for (const wrong of [TOK_OTHER_MINT, TOK_OTHER_OWNER, TOK_WRONG_PROGRAM, TOK_TOO_SHORT]) expect(found).not.toContain(wrong.pubkey)
})

test('Q-056-11 getTokenAccountsByOwner dataSlice gives only those bytes, shorter data gives fewer bytes, offset past the end gives empty data', async () => {
  const slice = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, { ...CONFIG, dataSlice: { offset: 30, length: 4 } }])
  expect(slice.status, slice.body).toBe(200)
  expect(slice.json.result.value).toHaveLength(3)
  for (const entry of slice.json.result.value) expect(bytesOf(entry.account)).toEqual([21, 21, 31, 31])

  const tail = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, { ...CONFIG, dataSlice: { offset: 60, length: 20 } }])
  const byKey = new Map<string, any>(tail.json.result.value.map((e: any) => [e.pubkey, e]))
  expect(bytesOf(byKey.get(TOK_64.pubkey).account)).toHaveLength(4)
  expect(bytesOf(byKey.get(TOK_1.pubkey).account)).toHaveLength(20)

  const past = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, { ...CONFIG, dataSlice: { offset: 64, length: 8 } }])
  expect(bytesOf(past.json.result.value.find((e: any) => e.pubkey === TOK_64.pubkey).account)).toEqual([])
})

test('Q-056-12 getTokenAccountsByOwner works without a config object only if the mint filter is given; a missing filter is an error, not a crash', async () => {
  const noFilter = await server.rpc('getTokenAccountsByOwner', [WALLET])
  expect(noFilter.json?.error?.code, noFilter.body).toBe(-32602)
  expectNoInnerDetails(noFilter)
  const badMint = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: 'bad-mint-0' }, CONFIG])
  expect(badMint.json?.error?.code, badMint.body).toBe(-32602)
  const badSlice = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, { ...CONFIG, dataSlice: { offset: 'a', length: 1 } }])
  expect(badSlice.json?.error?.code, badSlice.body).toBe(-32602)
  expectNoInnerDetails(badSlice)
})

test('Q-056-13 getTokenAccountsByOwner sees an account put or removed through the admin endpoints', async () => {
  const added = account(key(60), TOKEN_2022_PROGRAM, 3000, tokenData(21, 31, 200))
  expect((await server.admin('PUT', '/admin/accounts', [added])).status).toBeLessThan(300)
  try {
    const withIt = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
    expect(pubkeys(withIt.json.result.value)).toContain(added.pubkey)
  } finally {
    expect((await server.admin('DELETE', `/admin/accounts/${added.pubkey}`)).status).toBeLessThan(300)
  }
  const without = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(pubkeys(without.json.result.value)).not.toContain(added.pubkey)
})

// ---- Refusals and counting --------------------------------------------------

test('Q-056-14 with getTokenAccountsByOwner refused, it gets HTTP 403, code -32602, message "Refused by fake server", and no inner details', async () => {
  await setRefusals(['getTokenAccountsByOwner'])
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(answer.status, answer.body).toBe(403)
  expect(answer.json.error.code).toBe(-32602)
  expect(answer.json.error.message).toBe('Refused by fake server')
  expect(answer.json.id).toBe(answer.id)
  expect(answer.json.result).toBeUndefined()
  expectNoInnerDetails(answer)
})

test('Q-056-15 with getTokenAccountsByOwner refused, getMultipleAccounts with dataSlice and the other methods still answer', async () => {
  await setRefusals(['getTokenAccountsByOwner'])
  const gma = await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 0, length: 2 } }])
  expect(gma.status, gma.body).toBe(200)
  expect(bytesOf(gma.json.result.value[0])).toEqual([10, 11])
  expect((await server.rpc('getSlot')).status).toBe(200)
  expect((await server.rpc('getAccountInfo', [SHORT.pubkey, CONFIG])).status).toBe(200)
})

test('Q-056-16 refused getTokenAccountsByOwner calls count as requests of that method; answered calls count too', async () => {
  await setRefusals(['getTokenAccountsByOwner'])
  expect((await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])).status).toBe(403)
  expect((await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])).status).toBe(403)
  let all = await counts()
  expect(all.getTokenAccountsByOwner).toBe(2)
  await setRefusals([])
  expect((await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])).status).toBe(200)
  await server.rpc('getMultipleAccounts', [[SHORT.pubkey], { ...CONFIG, dataSlice: { offset: 0, length: 1 } }])
  all = await counts()
  expect(all.getTokenAccountsByOwner).toBe(3)
  expect(all.getMultipleAccounts).toBe(1)
})

test('Q-056-17 turning refusals off makes getTokenAccountsByOwner answer again; the account limit does not affect it', async () => {
  await setRefusals([], 1)
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(answer.status, answer.body).toBe(200)
  const refusedGma = await server.rpc('getMultipleAccounts', [[SHORT.pubkey, LONG.pubkey], CONFIG])
  expect(refusedGma.status).toBe(403)
  await setRefusals(['getTokenAccountsByOwner'])
  expect((await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])).status).toBe(403)
  await setRefusals([], null)
  const again = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(again.status, again.body).toBe(200)
  expect(again.json.result.value.length).toBe(3)
})

test('Q-056-18 refusals do not apply in mode DOWN: the answer is the mode answer (HTTP 503)', async () => {
  await setRefusals(['getTokenAccountsByOwner'])
  expect((await server.admin('POST', '/admin/mode', { mode: 'DOWN' })).status).toBeLessThan(300)
  const answer = await server.rpc('getTokenAccountsByOwner', [WALLET, { mint: MINT }, CONFIG])
  expect(answer.status).toBe(503)
})
