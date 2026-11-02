import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-78: the observer event of the RPC client keeps the HTTP status
// and the RPC message (architecture.md 4.1 observer rules). The client is a library with no HTTP API
// of its own, so QA drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/Qa078ObserverEventIntegrationTest.kt) into a clean clone of the commit under test, runs
// it there with Gradle against the fake RPC server, and checks the result of each scenario.
// The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa078ObserverEventIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa078/Qa078ObserverEventIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa078.Qa078ObserverEventIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-078-1', 'DOWN gives HTTP_STATUS 503, no code or message'],
  ['Q-078-2', 'non-2xx text gives HTTP_STATUS 429'],
  ['Q-078-3', 'refused method gives RPC_ERROR -32602, 403, Refused by fake server'],
  ['Q-078-4', 'account limit gives RPC_ERROR -32602, 403, server message'],
  ['Q-078-5', 'RPC_ERROR mode gives -32005, 200, server message'],
  ['Q-078-6', 'error in HTTP 200 gives RPC_ERROR 429, 200, message'],
  ['Q-078-7', 'error object in HTTP 500 gives RPC_ERROR with status, code, message'],
  ['Q-078-8', 'TIMEOUT event has no status, code, message'],
  ['Q-078-9', 'TRANSPORT event has no status, code, message'],
  ['Q-078-10', 'BAD_RESPONSE event has no status, code, message'],
  ['Q-078-11', 'method name in success events of all five methods'],
  ['Q-078-12', 'method name in failure events of all five methods'],
  ['Q-078-13', 'getEpochInfo event slot is absoluteSlot'],
  ['Q-078-14', '101 addresses give no event'],
  ['Q-078-15', '100 addresses give one event'],
  ['Q-078-16', 'no event holds the URL'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
const results = new Map<string, CaseResult>()

function decode(text: string): string {
  return text
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
    .replace(/&amp;/g, '&')
}

test.beforeAll(() => {
  test.setTimeout(20 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  const run = checkout.gradle(':solana-rpc:test', '--tests', QA_CLASS, '--continue')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'solana-rpc', 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes('Qa078ObserverEventIntegrationTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput)}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 4000) })
  }
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
