import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-58: account slices, token accounts by owner, and scans of the RPC client and pool
// (architecture.md 4.1, ADR-004, ADR-009). The client is a library with no HTTP API of its own,
// so QA drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/Qa058ScanIntegrationTest.kt) into a clean clone of the commit under test,
// runs it there with Gradle against the fake RPC server, and checks the result of each scenario.
// The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa058ScanIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa058/Qa058ScanIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa058.Qa058ScanIntegrationTest'
const MARKER = 'QaUrlMarker58'

const SCENARIOS: Array<[string, string]> = [
  ['Q-058-1', 'getMultipleAccounts with dataSlice'],
  ['Q-058-2', 'getMultipleAccounts slice beyond data, and without slice'],
  ['Q-058-3', 'getTokenAccountsByOwner gives the accounts and the slot'],
  ['Q-058-4', 'getTokenAccountsByOwner with dataSlice'],
  ['Q-058-5', 'getTokenAccountsByOwner with no match'],
  ['Q-058-6', 'getProgramAccounts with filters and dataSlice'],
  ['Q-058-7', 'scan of 200000 accounts with 256 MB heap'],
  ['Q-058-8', 'slow answer: scan-timeout for scans, request-timeout for others'],
  ['Q-058-9', 'short scan-timeout fails a scan with TIMEOUT'],
  ['Q-058-10', 'hanging server fails a scan near scan-timeout'],
  ['Q-058-11', 'cut answer fails the scan, client never calls onRestart'],
  ['Q-058-12', 'non-JSON scan answer gives BAD_RESPONSE'],
  ['Q-058-13', 'pool: broken scan then next provider gives onRestart once'],
  ['Q-058-14', 'pool: refused token account scan goes on, refuser stays up'],
  ['Q-058-15', 'pool: paid backup gets a refused scan only'],
  ['Q-058-16', 'pool: all refuse gives NoProviderAvailable'],
  ['Q-058-17', 'pool: getMultipleAccounts with dataSlice and failover'],
  ['Q-058-18', 'pool: no working provider for a scan'],
  ['Q-058-19', 'observer: one success event per scan'],
  ['Q-058-20', 'observer: one failure event for a cut scan'],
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
  const file = readdirSync(dir).find((name) => name.includes('Qa058ScanIntegrationTest'))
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

