import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-52: the Orca Whirlpools swap math and pool build in solana-dex (architecture.md 6.3 to 6.6). This is a library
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
    source: 'Qa052OrcaWhirlpoolsSwapTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/orca/whirlpools/qa052/Qa052OrcaWhirlpoolsSwapTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.orca.whirlpools.qa052.Qa052OrcaWhirlpoolsSwapTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-052-1', 'F-11 AC 1 a pool is built from real accounts of both tick array formats and quotes in both directions'],
  ['Q-052-2', 'F-13 AC 1 the quote equals the exact input swap for many amounts, both directions, tick crossings included'],
  ['Q-052-3', 'F-13 AC 1 every committed vector gives exactly the expected output'],
  ['Q-052-4', 'F-13 AC 1 the output never falls when the input grows, and a tiny input gives zero not a crash'],
  ['Q-052-5', 'F-13 AC 8 transfer fee mints change the quote by the rule of 6-3 in both directions'],
  ['Q-052-6', 'F-13 AC 9 an input larger than the read tick arrays can take gives NotEnoughLiquidity, with an exact limit'],
  ['Q-052-7', 'F-13 AC 9 a pool with no tick array read gives NotEnoughLiquidity'],
  ['Q-052-8', 'F-13 AC 9 tech a missing tick array has no liquidity and the swap never jumps over it, both directions, absent or null'],
  ['Q-052-9', 'tech a pool that is not a Whirlpool account, or has tick spacing 0, is a build failure'],
  ['Q-052-10', 'tech an adaptive fee pool without a valid oracle, or not yet open, is a build failure'],
  ['Q-052-11', 'F-13 AC 1 the quote is a pure function, the same input gives the same output from many threads'],
  ['Q-052-12', 'tech the vector script, package lock and README are committed in test-vectors'],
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
