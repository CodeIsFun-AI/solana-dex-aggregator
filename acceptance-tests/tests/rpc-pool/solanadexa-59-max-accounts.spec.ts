import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-59: the account limit per provider and call (architecture.md 4.2 rule 3, ADR-012,
// SOLANADEXA-10 AC 2 and AC 7). The pool has no HTTP API, so QA drives it through its public Kotlin API: this spec
// copies QA's Kotlin test class (qa-tests/Qa059MaxAccountsIntegrationTest.kt) into a clean clone of the commit
// under test, runs it there with Gradle against fake RPC servers, and checks the result of each scenario.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa059MaxAccountsIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa059/Qa059MaxAccountsIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa059.Qa059MaxAccountsIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-059-1', 'AC 2: calls of 100 addresses go only to F2, paid gets nothing'],
  ['Q-059-2', 'AC 7: F1 still gets 10-address calls and other methods'],
  ['Q-059-3', 'edge: 10 allowed, 11 skipped for limit 10'],
  ['Q-059-4', 'skipped provider has no request, error, or observer event'],
  ['Q-059-5', 'every provider skipped gives NoProviderAvailable, no request'],
  ['Q-059-6', 'F1 skipped and F2 down: paid takes the call'],
  ['Q-059-7', 'default max-accounts 100'],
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
  const file = readdirSync(dir).find((name) => name.includes('Qa059MaxAccountsIntegrationTest'))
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
