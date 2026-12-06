import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-63: spot price of the five DEX adapters (architecture.md 6.4, 6.6).
// The adapters are a library with no HTTP API, so QA drives them through their public Kotlin API: this spec copies QA's Kotlin
// test class (qa-tests/) into a clean clone of the commit under test, runs it there with Gradle, and checks each scenario.
// No product file of the clone is changed. NFR-3 (core does not change) is checked with git in the last scenario.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa063SpotPriceTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/pool/qa063/Qa063SpotPriceTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.pool.qa063.Qa063SpotPriceTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-063-1', 'F-11 AC 2 CLMM price is sqrtPrice squared over 2 to the 128 from the pool account'],
  ['Q-063-2', 'F-11 AC 2 CLMM price agrees with the current tick of the same pool'],
  ['Q-063-3', 'F-11 AC 2 Whirlpool price is sqrtPrice squared over 2 to the 128 from the pool account'],
  ['Q-063-4', 'F-11 AC 2 Whirlpool price agrees with the current tick of the same pool'],
  ['Q-063-5', 'F-11 AC 2 DLMM price is one plus binStep over 10000 to the activeId, within 0_1 percent'],
  ['Q-063-6', 'F-11 AC 2 DLMM price for a changed active id and bin step follows the rule'],
  ['Q-063-7', 'F-11 AC 2 AMM v4 price is reserve B over reserve A'],
  ['Q-063-8', 'F-11 AC 2 CPMM price is reserve B over reserve A'],
  ['Q-063-9', 'F-11 AC 7 AMM v4 and CPMM with empty reserves give null'],
  ['Q-063-10', 'F-11 AC 7 CLMM and Whirlpool with a zero square root price give null'],
  ['Q-063-11', 'F-11 AC 7 DLMM pair that is not enabled gives null'],
  ['Q-063-12', 'technical a wrong owner, a wrong size and cut data give null and never throw'],
  ['Q-063-13', 'technical DLMM active id outside the bin range or extreme gives null and never throws'],
  ['Q-063-14', 'technical the spot price is an exact fraction with a positive denominator'],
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

test('Q-063-15 NFR-3 the branch changes nothing in core and no product code outside solana-dex', () => {
  const root = join(__dirname, '..', '..', '..')
  const base = execFileSync('git', ['merge-base', 'main', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()
  const changed = execFileSync('git', ['diff', '--name-only', `${base}..HEAD`], { cwd: root, encoding: 'utf8' })
    .split('\n')
    .filter((line) => line.length > 0)
  const coreChanges = changed.filter((file) => file.startsWith('core/'))
  expect(coreChanges, `core changed: ${coreChanges.join(', ')}`).toEqual([])
  const productChanges = changed.filter(
    (file) =>
      (file.includes('/src/main/') && !file.startsWith('solana-dex/') && !file.startsWith('solana-indexer/')) ||
      file.endsWith('.gradle.kts'),
  )
  expect(productChanges, `product code changed: ${productChanges.join(', ')}`).toEqual([])
})
