import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-46: SolanaPool and the DEX adapter contract in solana-dex (architecture.md 6.3, 6.4). This is a library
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
    source: 'Qa046SolanaPoolTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/pool/qa046/Qa046SolanaPoolTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.pool.qa046.Qa046SolanaPoolTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-046-1', 'AC 13-8 no fee on either mint gives the math output'],
  ['Q-046-2', 'AC 13-8 fee on the input is taken before the math'],
  ['Q-046-3', 'AC 13-8 fee on the output is taken after the math'],
  ['Q-046-4', 'AC 13-8 fee on both mints'],
  ['Q-046-5', 'AC 13-8 fees on both mints in the other direction use the right mint for each side'],
  ['Q-046-6', 'AC 13-8 a fee only on the other mint does not touch the quote'],
  ['Q-046-7', 'AC 13-8 net input of 0 gives Filled 0 and the math is not called'],
  ['Q-046-8', 'AC 13-8 net input of 1 goes to the math'],
  ['Q-046-9', 'AC 13-8 the maximum fee caps the fee on both sides'],
  ['Q-046-10', 'AC 13-8 the epoch picks the older or the newer fee'],
  ['Q-046-11', 'AC 13-8 an output of 0 after the math gives Filled 0'],
  ['Q-046-12', 'AC 13-8 the output fee can take the whole gross output'],
  ['Q-046-13', '5-2 not enough liquidity from the math is passed on'],
  ['Q-046-14', '5-2 a null data time gives NotEnoughLiquidity and the math is not called'],
  ['Q-046-15', '5-2 the pool shows its id, dex, tokens and data time'],
  ['Q-046-16', 'Technical quote is pure, the same inputs give the same output'],
  ['Q-046-17', 'Technical quote is safe from many threads'],
  ['Q-046-18', 'AC 13-8 amounts at the 64-bit limit are exact'],
  ['Q-046-19', '6-4 an adapter written outside the package builds a pool that quotes with the context fees'],
  ['Q-046-20', '6-4 a build failure carries a reason and no pool'],
  ['Q-046-21', '6-4 decodePool gives null for an account of another program, decodeKeys for a short slice'],
  ['Q-046-22', '6-4 the registry is one list of adapters with unique names and programs'],
  ['Q-046-23', 'AC 13-11 core has no Solana type or word in its main code'],
  ['Q-046-24', 'AC 13-11 the build file of core uses no other project module'],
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
