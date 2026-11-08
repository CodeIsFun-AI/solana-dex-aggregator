import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-31: the Solana JSON-RPC client for one provider
// (architecture.md 4.1, ADR-004, ADR-009). The client is a library with no HTTP API of its own,
// so QA drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/Qa031ClientIntegrationTest.kt) into a clean clone of the commit under test,
// runs it there with Gradle against the fake RPC server, and checks the result of each scenario.
// The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa031ClientIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa031/Qa031ClientIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa031.Qa031ClientIntegrationTest'
const MARKER = 'QaUrlMarker31'

const SCENARIOS: Array<[string, string]> = [
  ['Q-031-1', 'getSlot gives the slot'],
  ['Q-031-2', 'getEpochInfo gives the epoch data'],
  ['Q-031-3', 'getAccountInfo gives the account'],
  ['Q-031-4', 'getAccountInfo gives missing'],
  ['Q-031-5', 'getMultipleAccounts keeps the order'],
  ['Q-031-6', 'getMultipleAccounts takes 100 addresses'],
  ['Q-031-7', 'getMultipleAccounts refuses 101 addresses before sending'],
  ['Q-031-8', 'scan with dataSize'],
  ['Q-031-9', 'scan with memcmp'],
  ['Q-031-10', 'scan with dataSlice'],
  ['Q-031-11', 'scan matches the raw answer'],
  ['Q-031-12', 'scan with no match'],
  ['Q-031-13', 'DOWN gives HTTP_STATUS'],
  ['Q-031-14', 'HANG gives TIMEOUT at scan-timeout for a scan, at request-timeout for other calls'],
  ['Q-031-15', 'RPC_ERROR mode gives -32005'],
  ['Q-031-16', 'stopped server gives TRANSPORT'],
  ['Q-031-17', 'non-JSON 2xx gives BAD_RESPONSE'],
  ['Q-031-18', 'wrong-shape 2xx gives BAD_RESPONSE'],
  ['Q-031-19', 'refused method gives RPC_ERROR -32602, 403'],
  ['Q-031-20', 'account limit gives RPC_ERROR -32602, 403'],
  ['Q-031-21', 'JSON-RPC error in HTTP 200 gives RPC_ERROR 429'],
  ['Q-031-22', 'non-2xx with error object gives RPC_ERROR'],
  ['Q-031-23', 'non-2xx without error object gives HTTP_STATUS'],
  ['Q-031-24', 'observer: one success event per call'],
  ['Q-031-25', 'observer: one failure event per error kind'],
  ['Q-031-26', 'one call, one HTTP request'],
  ['Q-031-27', 'a failed call is not retried'],
  ['Q-031-28', 'commitment, encoding, withContext'],
  ['Q-031-29', 'no exception message or log holds the URL'],
  ['Q-031-30', 'unusable URL refused without the URL'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
let reportXml = ''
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
  const file = readdirSync(dir).find((name) => name.includes('Qa031ClientIntegrationTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput)}`)
  reportXml = readFileSync(join(dir, file), 'utf8')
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

test('Q-031-29 (log) the test output of the client holds no URL marker', () => {
  const outputs = [...reportXml.matchAll(/<system-(?:out|err)><!\[CDATA\[([\s\S]*?)\]\]><\/system-(?:out|err)>/g)].map((m) => m[1])
  for (const output of outputs) expect(output.toLowerCase()).not.toContain(MARKER.toLowerCase())
})
