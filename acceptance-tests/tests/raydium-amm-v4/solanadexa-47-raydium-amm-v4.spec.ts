import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-47: the Raydium AMM v4 adapter in solana-dex (architecture.md 6.4, 6.5, 6.6). This is a library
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
    source: 'Qa047RaydiumAmmTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/raydium/amm/qa047/Qa047RaydiumAmmTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.raydium.amm.qa047.Qa047RaydiumAmmTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-047-1', 'F-11 AC 1 a real SOL-USDC pool decodes with its mints and vaults'],
  ['Q-047-2', 'F-11 AC 1 real SOL-USDT and RAY-USDC pools decode'],
  ['Q-047-3', '6-4 adapter facts and discovery filter'],
  ['Q-047-4', '6-4 decodeKeys on the discovery slice gives the same keys as decodePool'],
  ['Q-047-5', '6-4 liveAccounts are both vaults'],
  ['Q-047-6', 'F-13 AC 1 quotes of real pools in both directions equal the QA formula'],
  ['Q-047-7', 'F-13 AC 1 the fee is rounded up and the output down with a changed fee'],
  ['Q-047-8', '6-5 reserves are the vault amounts minus need_take_pnl'],
  ['Q-047-9', '6-5 any amount can be taken, no NotEnoughLiquidity from a constant product pool'],
  ['Q-047-10', 'F-13 AC 8 a transfer fee mint on the output is taken after the pool math'],
  ['Q-047-11', 'F-13 AC 8 a transfer fee mint on the input is taken before the pool math'],
  ['Q-047-12', 'technical a non-pool account of the program gives null'],
  ['Q-047-13', 'technical wrong owner gives null and a build failure'],
  ['Q-047-14', 'technical cut and longer data never crash, decode gives null'],
  ['Q-047-15', 'technical a status that does not allow swaps gives null and a build failure'],
  ['Q-047-16', 'technical bad vaults give a build failure and no crash'],
  ['Q-047-17', '6-5 a vault owned by the Token-2022 program builds a pool'],
  ['Q-047-18', 'technical a pool with no reserves left after need_take_pnl is a failure, not a crash'],
  ['Q-047-19', 'technical the committed vectors are at least 10 and equal the QA formula'],
  ['Q-047-20', '6-6 fixtures name their source and slot'],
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
