import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-50: the Raydium CLMM swap math and pool build in solana-dex (architecture.md 6.3 to 6.6, ADR-016, ADR-017). This is a library
// with no HTTP API, so QA drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/) into a clean clone of the commit under test, runs it there with Gradle, and checks each scenario.
// No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa050RaydiumClmmSwapTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/raydium/clmm/qa050/Qa050RaydiumClmmSwapTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.raydium.clmm.qa050.Qa050RaydiumClmmSwapTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-050-1', 'F-11 AC 1 a pool is built from real accounts and quotes in both directions'],
  ['Q-050-2', 'F-13 AC 1 the quote equals the exact input swap for many amounts, both directions, tick crossings included'],
  ['Q-050-3', 'F-13 AC 1 every committed vector gives exactly the expected output'],
  ['Q-050-4', 'F-13 AC 1 the output never falls when the input grows, and a tiny input gives zero not a crash'],
  ['Q-050-5', 'F-13 AC 8 transfer fee mints change the quote by the rule of 6-3 in both directions'],
  ['Q-050-6', 'F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity, with an exact limit'],
  ['Q-050-7', 'F-13 AC 9 a pool with no tick array read gives NotEnoughLiquidity'],
  ['Q-050-8', 'tech the swap stops before an initialized array that is not in accounts, going down'],
  ['Q-050-9', 'tech the swap stops before an initialized array that is not in accounts, going up'],
  ['Q-050-10', 'tech lastAccounts holds an extension, liveAccounts names the arrays beyond the pool bitmap'],
  ['Q-050-11', 'tech liveAccounts is a three argument interface method and other adapters ignore lastAccounts'],
  ['Q-050-12', 'tech a pool with swaps off, not open yet, a fixed-token fee, or no AmmConfig is a build failure'],
  ['Q-050-13', 'tech a tick with limit orders ends the swap before it (ADR-017)'],
  ['Q-050-14', 'tech the vector script and README are committed with enough vectors of every kind'],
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
