import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-48: the Raydium CPMM adapter in solana-dex (architecture.md 6.4, 6.5, 6.6). This is a library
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
    source: 'Qa048RaydiumCpmmTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/raydium/cpmm/qa048/Qa048RaydiumCpmmTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.raydium.cpmm.qa048.Qa048RaydiumCpmmTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-048-1', 'F-11 AC 1 real pools decode with their mints, vaults and AmmConfig'],
  ['Q-048-2', 'F-11 AC 1 a pool is built from the real accounts'],
  ['Q-048-3', '6-4 adapter facts and discovery filter'],
  ['Q-048-4', '6-4 decodeKeys on the discovery slice gives the same keys as decodePool'],
  ['Q-048-5', 'F-13 AC 1 quotes of real pools in both directions equal the QA formula'],
  ['Q-048-6', 'F-13 AC 1 trade fee is rounded up and output down with other fee rates'],
  ['Q-048-7', '6-5 reserves are the vault amounts minus protocol, fund and creator fees owed'],
  ['Q-048-8', '6-5 creator fee modes follow the program in both directions'],
  ['Q-048-9', '6-5 creator fee switched off gives no creator fee even with a rate in the config'],
  ['Q-048-10', '6-5 any amount can be taken, no NotEnoughLiquidity'],
  ['Q-048-11', 'F-13 AC 8 a transfer fee mint on the output is taken after the pool math'],
  ['Q-048-12', 'F-13 AC 8 a transfer fee mint on the input is taken before the pool math'],
  ['Q-048-13', 'technical a pool not open yet by chain time is a build failure'],
  ['Q-048-14', '6-4 a pool with the swap status bit off is a build failure'],
  ['Q-048-15', 'technical wrong owner, wrong tag and cut data never crash'],
  ['Q-048-16', 'technical a missing, wrong or cut AmmConfig is a build failure'],
  ['Q-048-17', 'technical bad vaults give a build failure and no crash'],
  ['Q-048-18', '6-5 a vault owned by the Token-2022 program builds a pool'],
  ['Q-048-19', 'technical a pool with no reserves left after the fees owed is a failure, not a crash'],
  ['Q-048-20', '6-4 spotPrice is reserve B over reserve A, after the fees owed'],
  ['Q-048-21', 'technical the committed vectors are at least 10 and equal the QA formula'],
  ['Q-048-22', '6-6 fixtures name their source and slot'],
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
