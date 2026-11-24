import { createServer, IncomingHttpHeaders, Server } from 'node:http'
import { createServer as createProbe } from 'node:net'

/** One request the fake Jupiter received, kept so a test can check it (request count, headers). */
export interface RecordedRequest {
  path: string
  query: Record<string, string>
  headers: IncomingHttpHeaders
}

/** One step of a quote answer, as Jupiter's `routePlan` holds it. */
export interface StepTemplate {
  label: string
  ammKey: string
  inputMint?: string
  outputMint?: string
  inAmount?: string
  outAmount?: string
  /** Share of the step's input, 0 to 10000. */
  bps: number
}

/** What the fake answers for one amount. The amount is the value of the `amount` query parameter. */
export type Scenario =
  | { kind: 'quote'; outAmount?: string; steps?: StepTemplate[] }
  | { kind: 'status'; status: number; body?: string }
  | { kind: 'raw'; body: string; contentType?: string }
  | { kind: 'delay'; delayMs: number; outAmount?: string }

/** The free local port, or `preferred` when it is free (technical-standards.md 10 names 8091). */
async function portOrFree(preferred: number): Promise<number> {
  return new Promise((resolvePort, reject) => {
    const probe = createProbe()
    probe.once('error', () => {
      probe.close(() => resolvePort(0))
    })
    probe.listen(preferred, '127.0.0.1', () => {
      const address = probe.address()
      const port = typeof address === 'object' && address ? address.port : preferred
      probe.close(() => resolvePort(port))
    })
  })
}

async function freePort(): Promise<number> {
  return new Promise((resolvePort, reject) => {
    const server = createProbe()
    server.once('error', reject)
    server.listen(0, '127.0.0.1', () => {
      const address = server.address()
      const port = typeof address === 'object' && address ? address.port : 0
      server.close(() => resolvePort(port))
    })
  })
}

/**
 * QA's own fake Jupiter (technical-standards.md 10: a small Node.js HTTP server, no new tool). It answers
 * `GET /swap/v2/build` on the port of the acceptance profile (8091) when it is free. A scenario is chosen by the
 * `amount` query parameter, so every test asks for its own answer; without a scenario it quotes 1:1 with one
 * Whirlpool step at 10000 bps. The real Jupiter API is never called (CN-12).
 */
export class FakeJupiter {
  readonly requests: RecordedRequest[] = []
  readonly scenarios = new Map<string, Scenario>()
  port = 0
  url = ''

  private server?: Server

  /** Starts the fake on port 8091 when it is free, otherwise on a free port. */
  async start(): Promise<void> {
    let preferred = await portOrFree(8091)
    if (preferred === 0) preferred = await freePort()
    this.port = preferred
    this.url = `http://127.0.0.1:${preferred}`
    this.server = createServer((request, response) => {
      // The 5 s time limit of the service can close the connection before a delayed answer is sent.
      response.on('error', () => {})
      const url = new URL(request.url ?? '/', 'http://127.0.0.1')
      const query: Record<string, string> = {}
      for (const [key, value] of url.searchParams) query[key] = value
      this.requests.push({ path: url.pathname, query, headers: request.headers })
      const scenario = this.scenarios.get(query.amount ?? '') ?? { kind: 'quote' }
      switch (scenario.kind) {
        case 'status':
          response.writeHead(scenario.status, { 'content-type': 'application/json' })
          response.end(scenario.body ?? '{"error":"QA scenario"}')
          return
        case 'raw':
          response.writeHead(200, { 'content-type': scenario.contentType ?? 'text/html' })
          response.end(scenario.body)
          return
        case 'delay':
          setTimeout(() => {
            if (response.writableEnded || response.destroyed) return
            this.answerQuote(response, query, scenario.outAmount)
          }, scenario.delayMs)
          return
        case 'quote':
          this.answerQuote(response, query, scenario.outAmount, scenario.steps)
          return
      }
    })
    await new Promise<void>((done, fail) => {
      this.server!.once('error', fail)
      this.server!.listen(this.port, '127.0.0.1', () => done())
    })
  }

  /** Requests received so far, for a "no request" or "one request" check. */
  count(): number {
    return this.requests.length
  }

  close(): void {
    this.server?.closeAllConnections?.()
    this.server?.close()
    this.server = undefined
  }

  private answerQuote(
    response: import('node:http').ServerResponse,
    query: Record<string, string>,
    outAmount?: string,
    templates?: StepTemplate[],
  ): void {
    const amount = query.amount ?? '0'
    const output = outAmount ?? amount
    const steps = templates ?? [{ label: 'Whirlpool', ammKey: 'qa75-jup-pool-1', bps: 10000 }]
    const routePlan = steps.map((step) => ({
      swapInfo: {
        label: step.label,
        ammKey: step.ammKey,
        inputMint: step.inputMint ?? query.inputMint,
        outputMint: step.outputMint ?? query.outputMint,
        inAmount: step.inAmount ?? amount,
        outAmount: step.outAmount ?? output,
      },
      bps: step.bps,
    }))
    const body = JSON.stringify({
      inputMint: query.inputMint,
      outputMint: query.outputMint,
      inAmount: amount,
      outAmount: output,
      routePlan,
    })
    response.writeHead(200, { 'content-type': 'application/json' })
    response.end(body)
  }
}
