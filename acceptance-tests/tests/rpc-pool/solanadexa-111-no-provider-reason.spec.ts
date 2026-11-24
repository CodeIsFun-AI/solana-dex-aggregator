import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-111: NoProviderAvailableException names the true reason, also for providers
// skipped by max-accounts (architecture.md 4.2 rules 3 and 6, ADR-004, ADR-009). The pool has no HTTP API, so QA
// drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/Qa111NoProviderReasonIntegrationTest.kt) into a clean clone of the commit under test, runs it there with
// Gradle against fake RPC servers, and checks the result of each scenario.
//
// Q-111-5 (the KDoc names the interrupted-call result) is a written check: QA read the class KDoc of
// `RpcProviderPool` and found the interrupted-call rule. It is not automated here.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa111NoProviderReasonIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa111/Qa111NoProviderReasonIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa111.Qa111NoProviderReasonIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-111-1', 'every provider skipped by max-accounts is named with its limit and the address count'],
  ['Q-111-2', 'tried and skipped providers are named with their true reasons'],
  ['Q-111-3', 'all providers down and none tried says no provider was up with an empty skipped list'],
  ['Q-111-4', 'no message holds a provider URL'],
  ['Q-111-6', 'provider choice is unchanged - free providers in turn, a fitting paid one takes the big call'],
  ['Q-111-7', "an interrupted call ends with that provider's RpcException and no provider changes state"],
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
  const file = readdirSync(dir).find((name) => name.includes('Qa111NoProviderReasonIntegrationTest'))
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
