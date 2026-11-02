import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-35: the chain-neutral market model, pool contract, market store, and
// freshness rules (architecture.md 5.1 to 5.4). The model is a library with no HTTP API, so QA drives it
// through its public Kotlin API: this spec copies QA's Kotlin test classes (qa-tests/) into a clean clone of
// the commit under test, runs them there with Gradle, and checks the result of each scenario.
// For the test helper pool, it adds `testImplementation(testFixtures(project(":core")))` to `solana-dex`,
// as a later task would. No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa035MarketModelTest.kt',
    target: 'core/src/test/kotlin/dexagg/core/market/qa035/Qa035MarketModelTest.kt',
    module: 'core',
    className: 'dexagg.core.market.qa035.Qa035MarketModelTest',
  },
  {
    source: 'Qa035TestPoolFixtureTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/qa035/Qa035TestPoolFixtureTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.qa035.Qa035TestPoolFixtureTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-035-1', 'a pool with null dataTime is never fresh'],
  ['Q-035-2', 'a pool exactly at the limit is fresh'],
  ['Q-035-3', 'a pool 1 ms over the limit is not fresh'],
  ['Q-035-4', 'age is now minus dataTime'],
  ['Q-035-5', 'route data age is the largest pool age'],
  ['Q-035-6', 'pools between two tokens, both token orders'],
  ['Q-035-7', 'pools between with no common pool or unknown token'],
  ['Q-035-8', 'pools of a token'],
  ['Q-035-9', 'token for an address'],
  ['Q-035-10', 'building fails on a missing pool token'],
  ['Q-035-11', 'FR-17 a token with no pool is not in the snapshot'],
  ['Q-035-12', 'snapshot is immutable'],
  ['Q-035-13', 'store starts empty'],
  ['Q-035-14', 'publish replaces the whole snapshot'],
  ['Q-035-15', '10,000 pools and 3,000 tokens build in < 100 ms'],
  ['Q-035-16', 'readers on many threads never see a mixed snapshot'],
  ['Q-035-17', 'own Pool works with snapshot and quote result'],
  ['Q-035-18', 'test pool from another module: constant product with fee'],
  ['Q-035-19', 'test pool largest input'],
  ['Q-035-20', 'test pool without dataTime'],
  ['Q-035-21', 'test pool goes into a snapshot'],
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
  checkout.addDependencies('solana-dex', 'testImplementation(testFixtures(project(":core")))')
  const args: string[] = []
  for (const qa of QA_CLASSES) {
    checkout.writeFile(qa.target, readFileSync(join(__dirname, 'qa-tests', qa.source), 'utf8'))
    args.push(`:${qa.module}:test`, '--tests', qa.className)
  }
  const run = checkout.gradle(...args, '--continue')
  gradleOutput = run.output
  for (const qa of QA_CLASSES) {
    const dir = join(checkout.dir, qa.module, 'build', 'test-results', 'test')
    let files: string[] = []
    try {
      files = readdirSync(dir)
    } catch {
      continue
    }
    const file = files.find((name) => name.includes(qa.className))
    if (!file) continue
    const reportXml = readFileSync(join(dir, file), 'utf8')
    const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
    for (const match of cases) {
      const name = decode(match[1])
      const body = match[3] ?? ''
      const id = name.split(' ')[0]
      const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
      results.set(id, { status, detail: decode(body).slice(0, 4000) })
    }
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
