import { expect, test } from '@playwright/test'
import { FakeRpcServer, key, keyBytes, base58, Snapshot, SnapshotAccount } from './fake-rpc-server'

// QA acceptance tests for SOLANADEXA-57: the WebSocket stream of the fake
// Solana RPC server (architecture.md 4.4, ADR-010). The server is started from
// the outside (`./gradlew :test-support:fake-rpc:run --args='--port .. --snapshot .. --ws-port ..'`)
// and used only through its WebSocket, `POST /`, and its admin endpoints.
// Technical criteria: shapes match the Solana PubSub documentation; CLOSED
// closes open connections and refuses new ones, UP accepts again; DROP sends
// slot messages and no account messages; no test waits a fixed time. "No
// message" is shown by message order (a later message arrives, an earlier one
// does not) except for the few checks of slot ticks, which watch a bounded
// window of conditions.

test.describe.configure({ mode: 'serial' })

const START_SLOT = 700_000_000
const PROGRAM = key(61)
const OTHER_PROGRAM = key(62)
const WAIT_MS = 15_000
const SUB_CONFIG = (filters: unknown[]) => ({ encoding: 'base64', commitment: 'confirmed', filters })

function filled(length: number, start: number): Uint8Array {
  return Uint8Array.from({ length }, (_, index) => (start + index) % 256)
}

function account(pubkey: string, owner: string, lamports: number, data: Uint8Array): SnapshotAccount {
  return { pubkey, owner, lamports, executable: false, data: Buffer.from(data).toString('base64') }
}

const SNAPSHOT: Snapshot = {
  slot: START_SLOT,
  epoch: 901,
  accounts: [account(key(70), PROGRAM, 1, filled(10, 0))],
}

const server = new FakeRpcServer()

/** A WebSocket client (Node's built-in one) that keeps every message in order. */
class Ws {
  readonly messages: any[] = []
  private readonly socket: WebSocket
  private cursor = 0
  closed = false
  private nextId = 1

  private constructor(socket: WebSocket) {
    this.socket = socket
    socket.addEventListener('message', (event) => this.messages.push(JSON.parse(String(event.data))))
    socket.addEventListener('close', () => {
      this.closed = true
    })
  }

  static async connect(url: string): Promise<Ws> {
    const socket = new WebSocket(url)
    await new Promise<void>((done, fail) => {
      socket.addEventListener('open', () => done(), { once: true })
      socket.addEventListener('error', () => fail(new Error('connection failed')), { once: true })
      socket.addEventListener('close', () => fail(new Error('connection closed before open')), { once: true })
    })
    return new Ws(socket)
  }

  /** True when a connection cannot be made (refused or closed at once). */
  static async refused(url: string): Promise<boolean> {
    const socket = new WebSocket(url)
    return await new Promise<boolean>((done) => {
      socket.addEventListener('open', () => {
        // Opened: it must then be closed by the server.
        socket.addEventListener('close', () => done(true), { once: true })
        setTimeout(() => {
          socket.close()
          done(false)
        }, 3000)
      })
      socket.addEventListener('error', () => done(true), { once: true })
      socket.addEventListener('close', () => done(true), { once: true })
    })
  }

  get open(): boolean {
    return this.socket.readyState === WebSocket.OPEN
  }

  sendRaw(text: string): void {
    this.socket.send(text)
  }

  /** Sends one request; returns its id. */
  send(method: string, params?: unknown[]): number {
    const id = this.nextId++
    const request: Record<string, unknown> = { jsonrpc: '2.0', id, method }
    if (params !== undefined) request.params = params
    this.socket.send(JSON.stringify(request))
    return id
  }

  /** Next message, in order, that matches (messages before it are skipped). */
  async next(match: (m: any) => boolean = () => true, timeoutMs = WAIT_MS): Promise<any> {
    await expect
      .poll(
        () => {
          while (this.cursor < this.messages.length) {
            if (match(this.messages[this.cursor])) return true
            this.cursor++
          }
          return false
        },
        { timeout: timeoutMs, intervals: [20] },
      )
      .toBe(true)
    return this.messages[this.cursor++]
  }

  /** The answer of request `id`. */
  async answer(id: number): Promise<any> {
    return this.next((m) => m.id === id)
  }

  async subscribe(method: string, params?: unknown[]): Promise<number> {
    const reply = await this.answer(this.send(method, params))
    expect(reply.error, JSON.stringify(reply)).toBeUndefined()
    expect(Number.isInteger(reply.result)).toBe(true)
    return reply.result
  }

  /** Reads every message that has already arrived and returns them, without waiting. */
  drain(): any[] {
    const rest = this.messages.slice(this.cursor)
    this.cursor = this.messages.length
    return rest
  }

  async waitClosed(): Promise<void> {
    await expect.poll(() => this.closed, { timeout: WAIT_MS, intervals: [20] }).toBe(true)
  }

  close(): void {
    this.socket.close()
  }
}

const isProgramNote = (m: any) => m.method === 'programNotification'
const isSlotNote = (m: any) => m.method === 'slotNotification'

const opened: Ws[] = []
async function connect(): Promise<Ws> {
  const ws = await Ws.connect(server.wsUrl)
  opened.push(ws)
  return ws
}

async function putAccounts(...accounts: SnapshotAccount[]): Promise<void> {
  const answer = await server.admin('PUT', '/admin/accounts', accounts)
  expect(answer.status, answer.body).toBe(204)
}

async function setSlot(slot: number): Promise<void> {
  const answer = await server.admin('POST', '/admin/slot', { slot })
  expect(answer.status, answer.body).toBe(204)
}

async function setStreamMode(mode: string): Promise<void> {
  const answer = await server.admin('POST', '/admin/stream-mode', { mode })
  expect(answer.status, answer.body).toBe(204)
}

async function setTicks(intervalMs: number | null): Promise<void> {
  const answer = await server.admin('POST', '/admin/slot-ticks', { intervalMs })
  expect(answer.status, answer.body).toBe(204)
}

async function getSlot(): Promise<number> {
  const answer = await server.rpc('getSlot')
  return answer.json.result
}

let slotCounter = START_SLOT + 1000
async function freshSlot(): Promise<number> {
  slotCounter += 100
  return slotCounter
}

test.beforeAll(async () => {
  test.setTimeout(15 * 60 * 1000)
  await server.start(SNAPSHOT, true)
})

test.afterAll(() => {
  server.stop()
})

test.beforeEach(async () => {
  await setStreamMode('UP')
  await setTicks(null)
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBe(204)
  await setSlot(await freshSlot())
})

test.afterEach(async () => {
  for (const ws of opened.splice(0)) ws.close()
  await expect
    .poll(async () => (await server.admin('GET', '/admin/stream')).json?.connections, { timeout: WAIT_MS, intervals: [50] })
    .toBe(0)
})

// ---- programSubscribe and programNotification ------------------------------

test('Q-057-1 programSubscribe answers with the request id and an integer subscription id', async () => {
  const ws = await connect()
  const id = ws.send('programSubscribe', [PROGRAM, SUB_CONFIG([{ dataSize: 20 }])])
  const reply = await ws.answer(id)
  expect(reply.jsonrpc).toBe('2.0')
  expect(reply.id).toBe(id)
  expect(Number.isInteger(reply.result)).toBe(true)
  expect(reply.error).toBeUndefined()
})

test('Q-057-2 a put account of the program sends a programNotification with the current slot and the account', async () => {
  const ws = await connect()
  const sub = await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const slot = await freshSlot()
  await setSlot(slot)
  const data = filled(20, 3)
  const acc = account(key(71), PROGRAM, 4242, data)
  await putAccounts(acc)
  const note = await ws.next(isProgramNote)
  expect(note.jsonrpc).toBe('2.0')
  expect(note.params.subscription).toBe(sub)
  expect(note.params.result.context.slot).toBe(slot)
  const value = note.params.result.value
  expect(value.pubkey).toBe(acc.pubkey)
  expect(value.account.lamports).toBe(4242)
  expect(value.account.owner).toBe(PROGRAM)
  expect(value.account.executable).toBe(false)
  expect(value.account.data[1]).toBe('base64')
  expect([...Buffer.from(value.account.data[0], 'base64')]).toEqual([...data])
})

test('Q-057-3 an account of another program sends no notification (shown by message order)', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await putAccounts(account(key(72), OTHER_PROGRAM, 1, filled(20, 0)))
  const matching = account(key(73), PROGRAM, 2, filled(20, 0))
  await putAccounts(matching)
  const note = await ws.next(isProgramNote)
  expect(note.params.result.value.pubkey).toBe(matching.pubkey)
  expect(ws.drain().filter(isProgramNote)).toEqual([])
})

test('Q-057-4 the dataSize filter lets only accounts of that size through', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([{ dataSize: 20 }])])
  await putAccounts(account(key(74), PROGRAM, 1, filled(19, 0)))
  await putAccounts(account(key(75), PROGRAM, 1, filled(21, 0)))
  const right = account(key(76), PROGRAM, 1, filled(20, 0))
  await putAccounts(right)
  const note = await ws.next(isProgramNote)
  expect(note.params.result.value.pubkey).toBe(right.pubkey)
  expect(ws.drain().filter(isProgramNote)).toEqual([])
})

test('Q-057-5 the memcmp filter (offset, base58 bytes) lets only matching accounts through', async () => {
  const ws = await connect()
  const wanted = Uint8Array.from([9, 8, 7])
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([{ memcmp: { offset: 4, bytes: base58(wanted) } }])])
  const wrongBytes = filled(20, 0)
  wrongBytes.set([9, 8, 6], 4)
  const wrongOffset = filled(20, 0)
  wrongOffset.set(wanted, 5)
  const rightBytes = filled(20, 0)
  rightBytes.set(wanted, 4)
  await putAccounts(account(key(77), PROGRAM, 1, wrongBytes))
  await putAccounts(account(key(78), PROGRAM, 1, wrongOffset))
  const right = account(key(79), PROGRAM, 1, rightBytes)
  await putAccounts(right)
  const note = await ws.next(isProgramNote)
  expect(note.params.result.value.pubkey).toBe(right.pubkey)
  expect(ws.drain().filter(isProgramNote)).toEqual([])
})

test('Q-057-6 dataSize and memcmp together: both must match', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([{ dataSize: 20 }, { memcmp: { offset: 0, bytes: base58(Uint8Array.from([5])) } }])])
  const sizeOnly = filled(20, 100)
  const memcmpOnly = filled(21, 5)
  memcmpOnly[0] = 5
  const both = filled(20, 0)
  both[0] = 5
  await putAccounts(account(key(80), PROGRAM, 1, sizeOnly))
  await putAccounts(account(key(81), PROGRAM, 1, memcmpOnly))
  await putAccounts(account(key(82), PROGRAM, 1, both))
  const note = await ws.next(isProgramNote)
  expect(note.params.result.value.pubkey).toBe(key(82))
  expect(ws.drain().filter(isProgramNote)).toEqual([])
})

test('Q-057-7 two subscriptions (two connections) each get the notification with their own subscription id', async () => {
  const a = await connect()
  const b = await connect()
  const subA = await a.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const subB = await b.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const subA2 = await a.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([{ dataSize: 20 }])])
  expect(new Set([subA, subA2]).size).toBe(2)
  await putAccounts(account(key(83), PROGRAM, 1, filled(20, 0)))
  const noteB = await b.next(isProgramNote)
  expect(noteB.params.subscription).toBe(subB)
  const first = await a.next(isProgramNote)
  const second = await a.next(isProgramNote)
  expect([first.params.subscription, second.params.subscription].sort()).toEqual([subA, subA2].sort())
})

test('Q-057-8 programUnsubscribe answers true and stops the notifications of that subscription', async () => {
  const ws = await connect()
  const sub1 = await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const sub2 = await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const reply = await ws.answer(ws.send('programUnsubscribe', [sub1]))
  expect(reply.result).toBe(true)
  await putAccounts(account(key(84), PROGRAM, 1, filled(20, 0)))
  const note = await ws.next(isProgramNote)
  expect(note.params.subscription).toBe(sub2)
  expect(ws.drain().filter(isProgramNote)).toEqual([])
})

// ---- slotSubscribe and slotNotification ------------------------------------

test('Q-057-9 slotSubscribe answers with an integer id; a slot change sends a slotNotification with slot, parent, root', async () => {
  const ws = await connect()
  const id = ws.send('slotSubscribe')
  const reply = await ws.answer(id)
  expect(reply.jsonrpc).toBe('2.0')
  expect(reply.id).toBe(id)
  expect(Number.isInteger(reply.result)).toBe(true)
  const slot = await freshSlot()
  await setSlot(slot)
  const note = await ws.next(isSlotNote)
  expect(note.jsonrpc).toBe('2.0')
  expect(note.params.subscription).toBe(reply.result)
  expect(note.params.result.slot).toBe(slot)
  expect(typeof note.params.result.parent).toBe('number')
  expect(typeof note.params.result.root).toBe('number')
  expect(note.params.result.parent).toBeLessThan(slot)
  expect(note.params.result.root).toBeLessThanOrEqual(slot)
})

test('Q-057-10 every slot change sends its own slotNotification, in order', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  const base = await freshSlot()
  for (const slot of [base, base + 1, base + 5]) {
    await setSlot(slot)
    const note = await ws.next(isSlotNote)
    expect(note.params.result.slot).toBe(slot)
  }
})

test('Q-057-11 slotUnsubscribe answers true and stops the slot notifications', async () => {
  const ws = await connect()
  const sub = await ws.subscribe('slotSubscribe')
  const other = await connect()
  await other.subscribe('slotSubscribe')
  const reply = await ws.answer(ws.send('slotUnsubscribe', [sub]))
  expect(reply.result).toBe(true)
  const slot = await freshSlot()
  await setSlot(slot)
  // The other connection got it; the order shows the server had sent by then.
  expect((await other.next(isSlotNote)).params.result.slot).toBe(slot)
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await putAccounts(account(key(85), PROGRAM, 1, filled(20, 0)))
  await ws.next(isProgramNote)
  expect(ws.drain().filter(isSlotNote)).toEqual([])
})

test('Q-057-12 a put account sends its notification with the slot at that time, after a slot change', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const slot = await freshSlot()
  await setSlot(slot)
  await putAccounts(account(key(86), PROGRAM, 1, filled(20, 0)))
  expect((await ws.next(isProgramNote)).params.result.context.slot).toBe(slot)
  await setSlot(slot + 7)
  await putAccounts(account(key(86), PROGRAM, 2, filled(20, 1)))
  const note = await ws.next(isProgramNote)
  expect(note.params.result.context.slot).toBe(slot + 7)
  expect(note.params.result.value.account.lamports).toBe(2)
})

// ---- Slot ticks ------------------------------------------------------------

test('Q-057-13 slot ticks are off at start: no slot changes and no slotNotification without a test action', async () => {
  // Own server: nothing has touched it.
  const fresh = new FakeRpcServer()
  try {
    await fresh.start(SNAPSHOT, true)
    const ws = await Ws.connect(fresh.wsUrl)
    await ws.subscribe('slotSubscribe')
    const before = (await fresh.rpc('getSlot')).json.result
    expect(before).toBe(START_SLOT)
    // A bounded window of conditions: slot must stay the start slot, no message.
    await expect
      .poll(async () => ((await fresh.rpc('getSlot')).json.result !== START_SLOT || ws.drain().length > 0), {
        timeout: 2000,
        intervals: [100],
      })
      .toBe(false)
    ws.close()
  } finally {
    fresh.stop()
  }
})

test('Q-057-14 slot ticks on: the slot grows by 1 each tick, with a slotNotification for each, and getSlot follows', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  const start = await getSlot()
  await setTicks(50)
  const seen: number[] = []
  while (seen.length < 4) seen.push((await ws.next(isSlotNote)).params.result.slot)
  for (let i = 1; i < seen.length; i++) expect(seen[i]).toBe(seen[i - 1] + 1)
  expect(seen[0]).toBeGreaterThan(start)
  await expect.poll(getSlot, { timeout: WAIT_MS }).toBeGreaterThanOrEqual(seen[3])
})

test('Q-057-15 slot ticks off again (intervalMs null): the slot stops changing', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  await setTicks(30)
  await ws.next(isSlotNote)
  await setTicks(null)
  // Tick already in flight: wait until the slot is steady over a bounded window.
  let last = -1
  await expect
    .poll(
      async () => {
        const slot = await getSlot()
        const steady = slot === last
        last = slot
        return steady
      },
      { timeout: WAIT_MS, intervals: [150] },
    )
    .toBe(true)
  ws.drain()
  await expect
    .poll(async () => (await getSlot()) !== last || ws.drain().length > 0, { timeout: 1500, intervals: [100] })
    .toBe(false)
})

test('Q-057-16 slot ticks work with the interval in ms: a new interval replaces the old one', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  await setTicks(5000)
  await setTicks(40)
  const first = (await ws.next(isSlotNote)).params.result.slot
  const second = (await ws.next(isSlotNote)).params.result.slot
  expect(second).toBe(first + 1)
})

// ---- Stream modes ----------------------------------------------------------

test('Q-057-17 SILENT: the connection stays open and no message is sent (slot and account changes); UP sends again', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await setStreamMode('SILENT')
  await setSlot(await freshSlot())
  await putAccounts(account(key(87), PROGRAM, 1, filled(20, 0)))
  await setTicks(30)
  // Ticks run at the server; the HTTP slot moves while nothing reaches the socket.
  const slotNow = await getSlot()
  await expect.poll(getSlot, { timeout: WAIT_MS, intervals: [30] }).toBeGreaterThan(slotNow + 2)
  expect(ws.open).toBe(true)
  expect(ws.drain()).toEqual([])
  await setTicks(null)
  await setStreamMode('UP')
  const slot = await freshSlot()
  await setSlot(slot)
  const note = await ws.next((m) => isSlotNote(m) && m.params.result.slot === slot)
  expect(note).toBeTruthy()
  expect(ws.open).toBe(true)
  await putAccounts(account(key(88), PROGRAM, 1, filled(20, 0)))
  expect((await ws.next(isProgramNote)).params.result.value.pubkey).toBe(key(88))
})

test('Q-057-18 DROP: slot messages are sent and account messages are dropped; UP sends account messages again', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await setStreamMode('DROP')
  await putAccounts(account(key(89), PROGRAM, 1, filled(20, 0)))
  const slot = await freshSlot()
  await setSlot(slot)
  const note = await ws.next(isSlotNote)
  expect(note.params.result.slot).toBe(slot)
  expect(ws.open).toBe(true)
  // The account change was put before the slot change: no account message came before it.
  expect(ws.drain().filter(isProgramNote)).toEqual([])
  await setSlot(slot + 1)
  await ws.next(isSlotNote)
  await setTicks(30)
  await ws.next(isSlotNote)
  await ws.next(isSlotNote)
  await setTicks(null)
  expect(ws.drain().filter(isProgramNote)).toEqual([])
  await setStreamMode('UP')
  await putAccounts(account(key(90), PROGRAM, 1, filled(20, 0)))
  expect((await ws.next(isProgramNote)).params.result.value.pubkey).toBe(key(90))
})

test('Q-057-19 CLOSED closes every open connection and refuses new ones; UP accepts connections again', async () => {
  const a = await connect()
  const b = await connect()
  await a.subscribe('slotSubscribe')
  await setStreamMode('CLOSED')
  await a.waitClosed()
  await b.waitClosed()
  expect(await Ws.refused(server.wsUrl)).toBe(true)
  expect(await Ws.refused(server.wsUrl)).toBe(true)
  await setStreamMode('UP')
  const c = await connect()
  const sub = await c.subscribe('slotSubscribe')
  const slot = await freshSlot()
  await setSlot(slot)
  const note = await c.next(isSlotNote)
  expect(note.params.subscription).toBe(sub)
  expect(note.params.result.slot).toBe(slot)
})

test('Q-057-20 the stream mode is apart from the HTTP mode: HTTP DOWN does not stop the stream', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  expect((await server.admin('POST', '/admin/mode', { mode: 'DOWN' })).status).toBe(204)
  const slot = await freshSlot()
  // Admin endpoints work in every HTTP mode.
  await setSlot(slot)
  expect((await ws.next(isSlotNote)).params.result.slot).toBe(slot)
  // And a stream mode change does not change the HTTP mode.
  await setStreamMode('SILENT')
  expect((await server.rpc('getSlot')).status).toBe(503)
  await setStreamMode('UP')
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBe(204)
  expect((await server.rpc('getSlot')).status).toBe(200)
})

// ---- Admin endpoints -------------------------------------------------------

test('Q-057-21 GET /admin/stream gives the open connections and the subscriptions per method', async () => {
  const empty = await server.admin('GET', '/admin/stream')
  expect(empty.status, empty.body).toBe(200)
  expect(empty.json.connections).toBe(0)
  const a = await connect()
  const b = await connect()
  await a.subscribe('slotSubscribe')
  await a.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await b.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const answer = await server.admin('GET', '/admin/stream')
  expect(answer.status, answer.body).toBe(200)
  expect(answer.json.connections).toBe(2)
  expect(answer.json.subscriptions.programSubscribe).toBe(2)
  expect(answer.json.subscriptions.slotSubscribe).toBe(1)
})

test('Q-057-22 unsubscribe and a closed connection lower the numbers of GET /admin/stream', async () => {
  const a = await connect()
  const b = await connect()
  const sub = await a.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  await b.subscribe('slotSubscribe')
  await a.subscribe('slotSubscribe')
  await a.answer(a.send('programUnsubscribe', [sub]))
  let answer = await server.admin('GET', '/admin/stream')
  expect(answer.json.subscriptions.programSubscribe ?? 0).toBe(0)
  expect(answer.json.subscriptions.slotSubscribe).toBe(2)
  a.close()
  await expect
    .poll(async () => (await server.admin('GET', '/admin/stream')).json.connections, { timeout: WAIT_MS, intervals: [50] })
    .toBe(1)
  answer = await server.admin('GET', '/admin/stream')
  expect(answer.json.subscriptions.slotSubscribe).toBe(1)
})

test('Q-057-23 POST /admin/stream-mode takes every mode (204) and refuses a bad body or value (400, nothing changes)', async () => {
  for (const mode of ['SILENT', 'DROP', 'CLOSED', 'UP']) {
    expect((await server.admin('POST', '/admin/stream-mode', { mode })).status, mode).toBe(204)
  }
  for (const body of [{ mode: 'BROKEN' }, {}, { mode: 5 }]) {
    const answer = await server.admin('POST', '/admin/stream-mode', body)
    expect(answer.status, JSON.stringify(body)).toBe(400)
    expect(typeof answer.json.error).toBe('string')
  }
  const raw = await fetch(`${server.url}/admin/stream-mode`, { method: 'POST', body: 'not json' })
  expect(raw.status).toBe(400)
  // Nothing changed: the mode is still UP, a connection works.
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
})

test('Q-057-24 POST /admin/slot-ticks refuses a bad body or a bad interval (400, nothing changes)', async () => {
  const ws = await connect()
  await ws.subscribe('slotSubscribe')
  const start = await getSlot()
  for (const body of [{ intervalMs: 'fast' }, { intervalMs: -5 }, { intervalMs: 0 }, {}]) {
    const answer = await server.admin('POST', '/admin/slot-ticks', body)
    expect(answer.status, JSON.stringify(body)).toBe(400)
    expect(typeof answer.json.error).toBe('string')
  }
  const raw = await fetch(`${server.url}/admin/slot-ticks`, { method: 'POST', body: '{{' })
  expect(raw.status).toBe(400)
  // Ticks stayed off: the slot did not move.
  await expect
    .poll(async () => (await getSlot()) !== start || ws.drain().length > 0, { timeout: 1000, intervals: [100] })
    .toBe(false)
})

test('Q-057-25 the stream admin endpoints work in every HTTP mode', async () => {
  expect((await server.admin('POST', '/admin/mode', { mode: 'DOWN' })).status).toBe(204)
  expect((await server.admin('GET', '/admin/stream')).status).toBe(200)
  await setStreamMode('UP')
  await setTicks(null)
})

test('Q-057-26 PUT /admin/accounts notifies on replace too, and the notification has the new data', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([{ dataSize: 20 }])])
  const pubkey = key(91)
  await putAccounts(account(pubkey, PROGRAM, 1, filled(20, 0)))
  await ws.next(isProgramNote)
  await putAccounts(account(pubkey, PROGRAM, 99, filled(20, 50)))
  const note = await ws.next(isProgramNote)
  expect(note.params.result.value.account.lamports).toBe(99)
  expect(Buffer.from(note.params.result.value.account.data[0], 'base64')[0]).toBe(50)
})

// ---- Bad requests (a crash or a stack trace is never right) -----------------

test('Q-057-27 bad stream requests get a JSON-RPC error without inner details, and the connection keeps working', async () => {
  const ws = await connect()
  ws.sendRaw('this is not json')
  const parseError = await ws.next((m) => m.error !== undefined)
  expect(parseError.error.code).toBe(-32700)
  ws.sendRaw(JSON.stringify({ jsonrpc: '2.0', id: 500 }))
  const noMethod = await ws.answer(500)
  expect(noMethod.error.code).toBe(-32600)
  const unknown = await ws.answer(ws.send('nonsenseMethod', []))
  expect(unknown.error.code).toBe(-32601)
  const badParams = await ws.answer(ws.send('programSubscribe', []))
  expect(badParams.error).toBeDefined()
  const badProgram = await ws.answer(ws.send('programSubscribe', ['not-a-key', SUB_CONFIG([])]))
  expect(badProgram.error).toBeDefined()
  for (const reply of [parseError, noMethod, unknown, badParams, badProgram]) {
    expect(JSON.stringify(reply)).not.toMatch(/Exception|\tat |\bat [a-z]+\.[a-z]+\.|dexagg\.|kotlin\.|java\./)
  }
  expect(ws.open).toBe(true)
  const sub = await ws.subscribe('slotSubscribe')
  expect(Number.isInteger(sub)).toBe(true)
})

test('Q-057-28 a subscription of another connection cannot be removed', async () => {
  const a = await connect()
  const b = await connect()
  const sub = await a.subscribe('slotSubscribe')
  const reply = await b.answer(b.send('slotUnsubscribe', [sub]))
  expect(reply.result).not.toBe(true)
  const slot = await freshSlot()
  await setSlot(slot)
  expect((await a.next(isSlotNote)).params.result.slot).toBe(slot)
})

test('Q-057-29 the HTTP side keeps working with the stream: getAccountInfo shows the put account', async () => {
  const ws = await connect()
  await ws.subscribe('programSubscribe', [PROGRAM, SUB_CONFIG([])])
  const acc = account(key(92), PROGRAM, 31337, filled(20, 0))
  await putAccounts(acc)
  await ws.next(isProgramNote)
  const answer = await server.rpc('getAccountInfo', [acc.pubkey, { encoding: 'base64' }])
  expect(answer.json.result.value.lamports).toBe(31337)
  void keyBytes
})
