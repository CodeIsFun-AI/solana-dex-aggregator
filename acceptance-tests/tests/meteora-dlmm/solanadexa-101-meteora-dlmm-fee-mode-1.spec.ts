import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-101: Meteora DLMM fee mode 1, the fee taken from the output (architecture.md 6.3,
// 6.5, ADR-022). This is a library with no HTTP API, so QA drives it through its public Kotlin API: this spec copies QA's
// Kotlin test classes (qa-tests/) into a clean clone of the commit under test, runs them there with Gradle, and checks
// each scenario. No product file of the clone is changed. The SOLANADEXA-054 and SOLANADEXA-100 classes run in the same
// clone, so their regression (vectors, bitmap safety, activation, Token-2022, order liquidity) is checked by Q-101-9.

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
    source: 'Qa101MeteoraDlmmFeeMode1Test.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qa101/Qa101MeteoraDlmmFeeMode1Test.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qa101.Qa101MeteoraDlmmFeeMode1Test',
  },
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
  ['Q-101-1', 'F-13 AC 1 every row of the vectors file gives exactly the expected output, also every fee mode 1 row'],
  ['Q-101-2', 'F-13 AC 1 QA reference swap with the fee from the output agrees with every vector row'],
  ['Q-101-3', 'F-13 AC 1 the three saved pairs with byte 36 = 1 build and their 144 vectors pass'],
  ['Q-101-4', 'tech fee mode 1 X to Y takes the fee from the output of a bin whose only liquidity is processed orders'],
  ['Q-101-5', 'F-13 AC 9 the not enough liquidity rows of the fee mode 1 pairs give NotEnoughLiquidity'],
  ['Q-101-6', 'F-13 AC 8 with fee mode 1 the output transfer fee comes after the DEX fee'],
  ['Q-101-7', 'tech byte 36 = 1 builds and byte 36 = 2 is still a build failure naming the field'],
  ['Q-101-8', 'tech the new pair vectors cover both directions, a small differing amount, crossed bins, two times, and not enough'],
]

/** The earlier scenarios that prove the rules this task must keep: every vector row and every DEX rule of the two tasks. */
const EARLIER_SCENARIOS = [
  ...Array.from({ length: 19 }, (_, i) => `Q-054-${i + 1}`),
  ...Array.from({ length: 10 }, (_, i) => `Q-100-${i + 1}`),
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
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-101-9 tech every earlier vector and DLMM acceptance scenario still passes', () => {
  for (const earlier of EARLIER_SCENARIOS) {
    const result = results.get(earlier)
    expect(result, `no result for the earlier scenario ${earlier}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, `${earlier}: ${result?.detail}`).toBe('passed')
  }
})
