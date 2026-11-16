import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-100: Meteora DLMM pair kinds and limit order liquidity of the 0.12.0 program
// (architecture.md 6.5, ADR-022). This is a library with no HTTP API, so QA drives it through its public Kotlin API:
// this spec copies QA's Kotlin test classes (qa-tests/) into a clean clone of the commit under test, runs them there with
// Gradle, and checks each scenario. No product file of the clone is changed. The earlier SOLANADEXA-54 scenarios run in
// the same clone, so their regression (bitmap safety, activation, the Token-2022 vector) is checked by Q-100-11.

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
    source: 'Qa100MeteoraDlmmPairKindsTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qa100/Qa100MeteoraDlmmPairKindsTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qa100.Qa100MeteoraDlmmPairKindsTest',
  },
  {
    source: 'Qa054MeteoraDlmmSwapTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qa054/Qa054MeteoraDlmmSwapTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qa054.Qa054MeteoraDlmmSwapTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-100-1', 'F-13 AC 1 every row of the 1.9.14 vectors gives exactly the expected output'],
  ['Q-100-2', 'F-13 AC 1 QA reference swap of the 1.9.14 program agrees with every vector row'],
  ['Q-100-3', 'F-13 AC 9 an input larger than the read bin arrays with their order liquidity gives NotEnoughLiquidity'],
  ['Q-100-4', 'F-11 AC 1 real pairs decode to the right pair kind'],
  ['Q-100-5', 'tech byte 35 = 0, 1, 2 build and 3 fails naming the field; byte 36 = 0, 1 build and 2 fails naming the field'],
  ['Q-100-6', 'tech order liquidity on the side that does not count for the direction is not used'],
  ['Q-100-7', 'tech a bin with only order liquidity is used, including the processed orders'],
  ['Q-100-8', 'tech a bin with pool, processed, and open liquidity is filled in the program order'],
  ['Q-100-9', 'tech a liquidity mining pair ignores non-zero bin bytes 112 to 143'],
  ['Q-100-10', 'tech the byte-35=1 vectors pass and equal the 1.7.5 outputs of that pair'],
  ['Q-100-11', 'tech the earlier DLMM acceptance scenarios still pass (bitmap safety, activation, Token-2022)'],
]

/** The earlier scenarios that prove the rules this task must keep: bitmap safety, activation, and the Token-2022 vector. */
const EARLIER_SCENARIOS = [
  'Q-054-8',
  'Q-054-9',
  'Q-054-10',
  'Q-054-11',
  'Q-054-12',
  'Q-054-13',
  'Q-054-14',
  'Q-054-15',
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
  for (const support of SUPPORT) {
    checkout.writeFile(support.target, readFileSync(join(__dirname, 'qa-tests', support.source), 'utf8'))
  }
  for (const qa of QA_CLASSES) {
    checkout.writeFile(qa.target, readFileSync(join(__dirname, 'qa-tests', qa.source), 'utf8'))
  }
  for (const qa of QA_CLASSES) {
    // One Gradle call per class: repeated --tests options on one task do not stay all in place.
    const run = checkout.gradle(`:${qa.module}:test`, '--tests', qa.className, '--continue')
    gradleOutput += run.output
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
    if (id === 'Q-100-11') {
      for (const earlier of EARLIER_SCENARIOS) {
        const result = results.get(earlier)
        expect(result, `no result for the earlier scenario ${earlier}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
        expect(result?.status, `${earlier}: ${result?.detail}`).toBe('passed')
      }
      return
    }
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
