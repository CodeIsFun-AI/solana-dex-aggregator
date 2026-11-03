import { mkdtempSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { CleanCheckout } from '../gradle-build/gradle-build'
import { freePort, RunningProcess } from '../web-ui/web-ui-service'

const BASE58_ALPHABET = '123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz'

/** Base58 text of the bytes, as Solana writes addresses and memcmp bytes. */
export function base58(bytes: Uint8Array): string {
  let value = 0n
  for (const byte of bytes) value = value * 256n + BigInt(byte)
  let text = ''
  while (value > 0n) {
    text = BASE58_ALPHABET[Number(value % 58n)] + text
    value /= 58n
  }
  for (const byte of bytes) {
    if (byte !== 0) break
    text = '1' + text
  }
  return text
}

/** A 32-byte key whose bytes are all `seed` (then base58 text). */
export function keyBytes(seed: number): Uint8Array {
  return new Uint8Array(32).fill(seed)
}

export function key(seed: number): string {
  return base58(keyBytes(seed))
}

export interface SnapshotAccount {
  pubkey: string
  owner: string
  lamports: number
  executable: boolean
  data: string
}

export interface Snapshot {
  slot: number
  epoch: number
  accounts: SnapshotAccount[]
}

export interface HttpAnswer {
  status: number
  body: string
  json: any
}

/**
 * The fake RPC server of the commit under test, started from the outside as
 * technical-standards.md 10 says:
 * `./gradlew :test-support:fake-rpc:run --args='--port <port> --snapshot <file>'`,
 * in a clean checkout.
 */
export class FakeRpcServer {
  readonly checkout = new CleanCheckout()
  private readonly snapshotDir = mkdtempSync(join(tmpdir(), 'dexagg-qa-snapshot-'))
  private process?: RunningProcess
  url = ''
  /** WebSocket URL of the stream; set when started with `withStream`. */
  wsUrl = ''
  private nextId = 1

  async start(snapshot: Snapshot, withStream = false): Promise<void> {
    const snapshotFile = join(this.snapshotDir, 'snapshot.json')
    writeFileSync(snapshotFile, JSON.stringify(snapshot, null, 2))
    const port = await freePort()
    const wsPort = withStream ? await freePort() : 0
    const wsArgument = withStream ? ` --ws-port ${wsPort}` : ''
    if (withStream) this.wsUrl = `ws://127.0.0.1:${wsPort}`
    this.process = new RunningProcess(
      './gradlew',
      ['--console=plain', ':test-support:fake-rpc:run', `--args=--port ${port} --snapshot ${snapshotFile}${wsArgument}`],
      this.checkout.dir,
    )
    this.url = `http://127.0.0.1:${port}`
    const end = Date.now() + 600_000
    for (;;) {
      if (await this.isUp()) return
      if (Date.now() > end) throw new Error(`the fake RPC server did not start\n${this.process.output().slice(-4000)}`)
      if (/BUILD FAILED|FAILURE:/.test(this.process.output())) {
        throw new Error(`the fake RPC server did not start\n${this.process.output().slice(-4000)}`)
      }
      await new Promise((done) => setTimeout(done, 300))
    }
  }

  private async isUp(): Promise<boolean> {
    try {
      const answer = await fetch(`${this.url}/admin/requests`, { signal: AbortSignal.timeout(2000) })
      return answer.status === 200
    } catch {
      return false
    }
  }

  output(): string {
    return this.process?.output() ?? ''
  }

  /** Sends a raw body to `POST /`. */
  async postRaw(body: string, timeoutMs = 10_000): Promise<HttpAnswer> {
    const answer = await fetch(`${this.url}/`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body,
      signal: AbortSignal.timeout(timeoutMs),
    })
    const text = await answer.text()
    let json: any = undefined
    try {
      json = text === '' ? undefined : JSON.parse(text)
    } catch {
      json = undefined
    }
    return { status: answer.status, body: text, json }
  }

  /** One JSON-RPC call; the id is checked by the caller when needed. */
  async rpc(method: string, params?: unknown[], timeoutMs = 10_000): Promise<HttpAnswer & { id: number }> {
    const id = this.nextId++
    const request: Record<string, unknown> = { jsonrpc: '2.0', id, method }
    if (params !== undefined) request.params = params
    return { ...(await this.postRaw(JSON.stringify(request), timeoutMs)), id }
  }

  async admin(method: string, path: string, body?: unknown): Promise<HttpAnswer> {
    const answer = await fetch(`${this.url}${path}`, {
      method,
      headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(10_000),
    })
    const text = await answer.text()
    let json: any = undefined
    try {
      json = text === '' ? undefined : JSON.parse(text)
    } catch {
      json = undefined
    }
    return { status: answer.status, body: text, json }
  }

  stop(): void {
    this.process?.stop()
    rmSync(this.snapshotDir, { recursive: true, force: true })
    this.checkout.remove()
  }
}
