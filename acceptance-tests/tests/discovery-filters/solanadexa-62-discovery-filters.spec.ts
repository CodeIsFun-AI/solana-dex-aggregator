import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { execFileSync } from 'node:child_process'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-62: discovery filters and pool keys of the five DEX adapters (architecture.md 6.4, 6.7).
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
    source: 'Qa062DiscoveryKeysTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/pool/qa062/Qa062DiscoveryKeysTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.pool.qa062.Qa062DiscoveryKeysTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-062-1', 'F-11 AC 1 every adapter has the discovery size, tag, offset and length of 6-7'],
  ['Q-062-2', 'F-11 AC 1 saved pool fixtures have the 6-7 size and type tag'],
  ['Q-062-3', 'technical the slice at the 6-7 offset gives the mints and vaults QA cut from the bytes'],
  ['Q-062-4', 'technical the slice keys equal decodePool of the same pool, in the same order'],
  ['Q-062-5', 'technical a slice that is one byte too short gives null'],
  ['Q-062-6', 'technical an empty slice and a very short slice give null and do not crash'],
  ['Q-062-7', 'technical the slice offset and length stay inside the pool size'],
  ['Q-062-8', '6-7 CPMM and CLMM have the same tag and are told apart by program and size'],
  ['Q-062-9', '6-7 a discovery slice from one DEX is not accepted as a pool of another by decodePool of the other'],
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

test('Q-062-10 NFR-3 the branch changes nothing in core and no product code outside solana-dex', () => {
  const root = join(__dirname, '..', '..', '..')
  const base = execFileSync('git', ['merge-base', 'main', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()
  const changed = execFileSync('git', ['diff', '--name-only', `${base}..HEAD`], { cwd: root, encoding: 'utf8' })
    .split('\n')
    .filter((line) => line.length > 0)
  const coreChanges = changed.filter((file) => file.startsWith('core/'))
  expect(coreChanges, `core changed: ${coreChanges.join(', ')}`).toEqual([])
  const productChanges = changed.filter(
    (file) => (file.includes('/src/main/') && !file.startsWith('solana-dex/') && !file.startsWith('solana-indexer/')) || file.endsWith('.gradle.kts'),
  )
  expect(productChanges, `product code changed: ${productChanges.join(', ')}`).toEqual([])
})
