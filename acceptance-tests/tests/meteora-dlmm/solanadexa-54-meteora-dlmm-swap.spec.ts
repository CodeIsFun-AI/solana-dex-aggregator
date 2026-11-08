import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-54: the Meteora DLMM swap math and pool build in solana-dex (architecture.md 6.3 to 6.6, ADR-016). This is a library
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

const SUPPORT: QaClass[] = [
  {
    source: 'QaDlmmSupport.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qasupport/QaDlmmSupport.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qasupport.QaDlmmSupport',
  },
]

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa054MeteoraDlmmSwapTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qa054/Qa054MeteoraDlmmSwapTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qa054.Qa054MeteoraDlmmSwapTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-054-1', 'F-11 AC 1 a pool is built from each real pair with its real accounts'],
  ['Q-054-2', 'F-13 AC 1 the vectors of the DLMM SDK give exactly the same output'],
  ['Q-054-3', 'F-13 AC 1 QA reference swap of the program agrees with the SDK vectors (checks QA own oracle)'],
  ['Q-054-4', 'F-13 AC 1 both directions at the edges of the variable fee update equal the program swap for a ladder of amounts'],
  ['Q-054-5', 'F-13 AC 1 the variable fee depends on the chain time of the build context'],
  ['Q-054-6', 'F-13 AC 9 an input larger than the read bin arrays can take gives NotEnoughLiquidity in both directions'],
  ['Q-054-7', 'F-13 AC 1 a tiny input gives Filled with whole numbers and never a crash'],
  ['Q-054-8', 'F-13 AC 8 a Token-2022 transfer fee mint changes the quote on the input and on the output'],
  ['Q-054-9', 'tech the bitmap marks a bin array that accounts lacks - the swap stops before it in both directions'],
  ['Q-054-10', 'tech with the arrays beyond the active one all missing only the active array can be used'],
  ['Q-054-11', 'tech the active bin array missing from accounts gives NotEnoughLiquidity, an unread extension does not crash'],
  ['Q-054-12', 'tech activation by slot - one slot before the point fails, at the point builds, slot null fails'],
  ['Q-054-13', 'tech activation by time - one second before the point fails, at the point builds'],
  ['Q-054-14', 'tech a status not 0 is a build failure, also when the activation point is reached'],
  ['Q-054-15', 'tech an activation type other than 0 or 1 is a build failure'],
  ['Q-054-16', 'tech BuildContext keeps working for callers that leave the slot out'],
  ['Q-054-17', 'tech buildPool and quote never throw on broken or cut chain data'],
  ['Q-054-18', 'tech the pool gives the same quote when called again and from many threads'],
  ['Q-054-19', 'tech the vectors file holds at least 10 vectors with both directions, three chain times, and a script with a README'],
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
  for (const support of SUPPORT) {
    checkout.writeFile(support.target, readFileSync(join(__dirname, 'qa-tests', support.source), 'utf8'))
  }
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
