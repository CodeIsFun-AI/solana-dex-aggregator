import { expect, test } from '@playwright/test'
import { randomBytes } from 'node:crypto'
import { createConnection } from 'node:net'
import { FakeRpcServer, key, Snapshot } from './fake-rpc-server'

// QA acceptance tests for SOLANADEXA-82: exact stream counts of the fake RPC
// server, and answers decided when a request is handled (architecture.md 4.4).
// The server is started from the outside (`./gradlew :test-support:fake-rpc:run
// --args='--port .. --snapshot .. --ws-port ..'`) and used only through its
// WebSocket and its admin endpoints. No test waits a fixed time for a result:
// every check waits with a time limit for a condition.
//
// Scenarios (QA plan):
// Q-082-1  quick aborts right after the socket opens: a programSubscribe (and
//          sometimes a slotSubscribe) is sent, then the socket is destroyed at
//          a random moment 0 to 4 ms after the connect starts.
// Q-082-2  quick aborts while the handshake may still run: the socket is
//          destroyed 0 to 4 ms after the connect starts, as the product
//          session's close() (HttpClient.shutdownNow) can do.
// Q-082-3  SILENT: the subscribe requests are counted though their answers
//          never come; a later answer on the same connection proves that no
//          answer came for them, and their notifications arrive in UP.

test.describe.configure({ mode: 'serial' })

const START_SLOT = 800_000_000
const PROGRAM = key(61)
const WAIT_MS = 15_000
const COUNT_END_MS = 5_000
const STABLE_MS = 1_500

const SNAPSHOT: Snapshot = { slot: START_SLOT, epoch: 902, accounts: [] }

const server = new FakeRpcServer()

interface Counts {
  connections: number
  program: number
  slot: number
}

/** The counts of `GET /admin/stream`, as every later task and test reads them. */
async function streamCounts(): Promise<Counts> {
  const answer = await server.admin('GET', '/admin/stream')
  expect(answer.status, answer.body).toBe(200)
  expect(answer.json, answer.body).toBeDefined()
  return {
    connections: answer.json.connections,
    program: answer.json.subscriptions.programSubscribe ?? 0,
    slot: answer.json.subscriptions.slotSubscribe ?? 0,
  }
}

const ZERO: Counts = { connections: 0, program: 0, slot: 0 }

/** Waits with a time limit until the counts are all 0. */
async function waitForZero(timeoutMs = COUNT_END_MS): Promise<void> {
  await expect.poll(async () => JSON.stringify(await streamCounts()), { timeout: timeoutMs, intervals: [25] }).toBe(JSON.stringify(ZERO))
}

/** Checks, for a bounded window, that the counts stay 0. */
async function countsStayZero(windowMs = STABLE_MS): Promise<void> {
  const end = Date.now() + windowMs
  while (Date.now() < end) {
    expect(await streamCounts(), 'the counts must stay 0').toEqual(ZERO)
    await new Promise((done) => setTimeout(done, 50))
  }
}

async function setStreamMode(mode: string): Promise<void> {
  const answer = await server.admin('POST', '/admin/stream-mode', { mode })
  expect(answer.status, answer.body).toBe(204)
}

async function putAccounts(accounts: Snapshot['accounts']): Promise<void> {
  const answer = await server.admin('PUT', '/admin/accounts', accounts)
  expect(answer.status, answer.body).toBe(204)
}

// ---- A raw WebSocket client for the quick aborts ---------------------------

function wsPort(): number {
  return Number(new URL(server.wsUrl).port)
}

function upgradeRequest(port: number): string {
  const nonce = randomBytes(16).toString('base64')
  return [
    'GET / HTTP/1.1',
    `Host: 127.0.0.1:${port}`,
    'Upgrade: websocket',
    'Connection: Upgrade',
    `Sec-WebSocket-Key: ${nonce}`,
    'Sec-WebSocket-Version: 13',
    '',
    '',
  ].join('\r\n')
}

/** A masked client text frame, as the WebSocket protocol wants from a client. */
function textFrame(text: string): Buffer {
  const payload = Buffer.from(text, 'utf8')
  const mask = randomBytes(4)
  const masked = Buffer.alloc(payload.length)
  for (let index = 0; index < payload.length; index++) masked[index] = payload[index] ^ mask[index % 4]
  const header =
    payload.length < 126
      ? Buffer.from([0x81, 0x80 | payload.length])
      : Buffer.from([0x81, 0x80 | 126, (payload.length >> 8) & 0xff, payload.length & 0xff])
  return Buffer.concat([header, mask, masked])
}

function subscribeRequest(id: number, method: string, params: unknown[]): string {
  return JSON.stringify({ jsonrpc: '2.0', id, method, params })
}

const PROGRAM_SUBSCRIBE = subscribeRequest(1, 'programSubscribe', [PROGRAM, { encoding: 'base64', commitment: 'confirmed', filters: [] }])
const SLOT_SUBSCRIBE = subscribeRequest(2, 'slotSubscribe', [])

const randomDelayMs = () => Math.floor(Math.random() * 5)

/**
 * One quick abort. `afterOpen`: send the subscribe requests as soon as the
 * server's 101 answer arrives, then destroy the socket. `anyMoment`: destroy
 * the socket 0 to 4 ms after the connect starts, possibly while the handshake
 * is still running; the subscribe requests go out if the 101 still arrives.
 */
function quickAbort(options: { afterOpen: boolean; withSlot: boolean; delayMs?: number }): Promise<void> {
  const port = wsPort()
  const started = Date.now()
  const delay = options.afterOpen ? 0 : (options.delayMs ?? randomDelayMs())
  const socket = createConnection({ host: '127.0.0.1', port })
  return new Promise<void>((done) => {
    let finished = false
    let upgraded = false
    const finish = () => {
      if (finished) return
      finished = true
      socket.destroy()
      done()
    }
    const timer = setTimeout(finish, Math.max(0, delay - (Date.now() - started)))
    socket.on('error', () => {
      clearTimeout(timer)
      finish()
    })
    socket.on('close', () => {
      clearTimeout(timer)
      finish()
    })
    socket.on('connect', () => socket.write(upgradeRequest(port)))
    socket.on('data', (chunk) => {
      if (upgraded || !chunk.toString('latin1').includes('101')) return
      upgraded = true
      socket.write(textFrame(PROGRAM_SUBSCRIBE))
      if (options.withSlot) socket.write(textFrame(SLOT_SUBSCRIBE))
      if (options.afterOpen) finish()
    })
  })
}

test.beforeAll(async () => {
  test.setTimeout(15 * 60 * 1000)
  await server.start(SNAPSHOT, true)
})

test.afterAll(() => server.stop())

test.beforeEach(async () => {
  await setStreamMode('UP')
  expect((await server.admin('POST', '/admin/mode', { mode: 'UP' })).status).toBe(204)
  await waitForZero()
})

// ---- Q-082-1 and Q-082-2: quick aborts ------------------------------------

test('Q-082-1 300 connections that subscribe and are aborted right after they open leave no count behind', async () => {
  const aborts: Promise<void>[] = []
  for (let index = 0; index < 300; index++) {
    aborts.push(quickAbort({ afterOpen: true, withSlot: index % 2 === 0 }))
  }
  await Promise.all(aborts)
  // The criterion: both counts reach 0 within 5 seconds, and they stay 0.
  await waitForZero()
  await countsStayZero()
})

test('Q-082-2 300 connections aborted 0 to 4 ms after the connect starts, while the handshake may still run, leave no count behind', async () => {
  const aborts: Promise<void>[] = []
  for (let index = 0; index < 300; index++) {
    aborts.push(quickAbort({ afterOpen: false, withSlot: index % 2 === 0 }))
  }
  await Promise.all(aborts)
  await waitForZero()
  await countsStayZero()
})

// ---- Q-082-3: SILENT ------------------------------------------------------

class Ws {
  readonly messages: any[] = []
  private readonly socket: WebSocket
  private cursor = 0
  private nextId = 100

  private constructor(socket: WebSocket) {
    this.socket = socket
    socket.addEventListener('message', (event) => this.messages.push(JSON.parse(String(event.data))))
  }

  static async connect(url: string): Promise<Ws> {
    const socket = new WebSocket(url)
    await new Promise<void>((done, fail) => {
      socket.addEventListener('open', () => done(), { once: true })
      socket.addEventListener('error', () => fail(new Error('connection failed')), { once: true })
    })
    return new Ws(socket)
  }

  send(method: string, params?: unknown[]): number {
    const id = this.nextId++
    const request: Record<string, unknown> = { jsonrpc: '2.0', id, method }
    if (params !== undefined) request.params = params
    this.socket.send(JSON.stringify(request))
    return id
  }

  async answer(id: number, timeoutMs = WAIT_MS): Promise<any> {
    await expect
      .poll(
        () => {
          while (this.cursor < this.messages.length) {
            if (this.messages[this.cursor].id === id) return true
            this.cursor++
          }
          return false
        },
        { timeout: timeoutMs, intervals: [20] },
      )
      .toBe(true)
    return this.messages[this.cursor++]
  }

  async next(match: (m: any) => boolean, timeoutMs = WAIT_MS): Promise<any> {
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

  drain(): any[] {
    const rest = this.messages.slice(this.cursor)
    this.cursor = this.messages.length
    return rest
  }

  close(): void {
    this.socket.close()
  }
}

const isProgramNote = (m: any) => m.method === 'programNotification'

test('Q-082-3 subscribe requests in SILENT are counted, their answers never come, and a later answer on the same connection shows it', async () => {
  await setStreamMode('SILENT')
  const ws = await Ws.connect(server.wsUrl)
  try {
    const programId = ws.send('programSubscribe', [PROGRAM, { encoding: 'base64', commitment: 'confirmed', filters: [] }])
    const slotId = ws.send('slotSubscribe')
    // Counted after the answer is decided, with no answer sent.
    await expect
      .poll(async () => JSON.stringify(await streamCounts()), { timeout: WAIT_MS, intervals: [25] })
      .toBe(JSON.stringify({ connections: 1, program: 1, slot: 1 }))

    // A later mode change does not change the answer already decided for them.
    await setStreamMode('UP')
    const laterId = ws.send('slotSubscribe')
    await ws.answer(laterId)

    // The later answer is the end of the check: no answer came for the two
    // requests handled in SILENT, first or after it.
    const seen = ws.drain()
    expect(seen.filter((m) => m.id === programId)).toEqual([])
    expect(seen.filter((m) => m.id === slotId)).toEqual([])

    // Their subscriptions exist: in UP they get notifications, but their
    // confirmations still never come.
    const slotNow = (await server.rpc('getSlot')).json.result as number
    expect((await server.admin('POST', '/admin/slot', { slot: slotNow + 1 })).status).toBe(204)
    const slotNote = await ws.next((m) => m.method === 'slotNotification')
    expect(slotNote.params.subscription).toBeDefined()
    await putAccounts([{ pubkey: key(93), owner: PROGRAM, lamports: 7, executable: false, data: Buffer.alloc(8).toString('base64') }])
    const note = await ws.next(isProgramNote)
    expect(note.params.result.value.pubkey).toBe(key(93))
    expect(ws.drain().filter((m) => m.id === programId || m.id === slotId)).toEqual([])
  } finally {
    ws.close()
    await waitForZero()
  }
})
