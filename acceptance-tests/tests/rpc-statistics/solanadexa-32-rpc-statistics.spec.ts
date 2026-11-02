import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-32: the RPC provider statistics collector (architecture.md 4.3,
// SOLANADEXA-16 AC 1, 2, 3, 4, 6, 7, 8 at module level). The collector is a library with no HTTP API yet
// (the endpoint is SOLANADEXA-34), so QA drives it through its public Kotlin API: this spec copies QA's
// Kotlin test class (qa-tests/Qa032RpcStatisticsIntegrationTest.kt) into a clean clone of the commit
// under test, runs it there with Gradle against the fake RPC server, and checks the result of each
// scenario. The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa032RpcStatisticsIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa032/Qa032RpcStatisticsIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa032.Qa032RpcStatisticsIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-032-1', 'AC 1 every provider in settings order with every number'],
  ['Q-032-2', 'AC 1 a taken snapshot does not change'],
  ['Q-032-3', 'percentiles of 1..100 ms are 80, 90, 95, 99'],
  ['Q-032-4', 'percentiles of 4 groups of durations'],
  ['Q-032-5', 'failed calls count in the percentiles'],
  ['Q-032-6', '60 s call recorded, sub-millisecond call counted'],
  ['Q-032-7', 'AC 2 slots 1000, 995, none give 0.0, 2.0, null'],
  ['Q-032-8', 'data delay 0.4 s per slot, one decimal place'],
  ['Q-032-9', 'highest slot per provider counts'],
  ['Q-032-10', 'same slot everywhere gives 0.0'],
  ['Q-032-11', 'AC 3 every error kind, also -32602, counts'],
  ['Q-032-12', 'AC 3 real client, mode DOWN raises errors'],
  ['Q-032-13', 'AC 3 real client, every failure kind raises errors'],
  ['Q-032-14', 'AC 4 a new collector starts from zero'],
  ['Q-032-15', 'AC 4 startedAt does not move'],
  ['Q-032-16', 'AC 6 no credit count'],
  ['Q-032-17', 'AC 7 unused provider null and zeros, then a number'],
  ['Q-032-18', 'AC 2 and AC 7 real client, three providers'],
  ['Q-032-19', 'getEpochInfo sets the slot from absoluteSlot'],
  ['Q-032-20', '101 addresses count nothing, 100 count one'],
  ['Q-032-21', 'many threads give exact totals'],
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
  const file = readdirSync(dir).find((name) => name.includes('Qa032RpcStatisticsIntegrationTest'))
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
