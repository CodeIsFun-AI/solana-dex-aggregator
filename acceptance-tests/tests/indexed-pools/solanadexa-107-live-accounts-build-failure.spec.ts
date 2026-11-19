import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-107: a failed live-account list is a build failure in every refresh
// (architecture.md 7.6 "Live-account list fails", 5.4, 7.8 step 5, 11; ADR-016).
// The indexed pools have no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit
// under test, runs it there with Gradle against the fake RPC server and a moved clock, then runs the whole backend
// build in the same clone.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa107LiveAccountsFailureTest.kt')
const QA_TARGET = 'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa107/Qa107LiveAccountsFailureTest.kt'
const QA_CLASS = 'dexagg.solana.indexer.qa107.Qa107LiveAccountsFailureTest'

const SCENARIOS: Array<[string, string]> = [
  [
    'Q-107-1',
    'SOLANADEXA-11 AC 11 a first catch-up whose liveAccounts fails gives Failed not no data yet with the answer read time',
  ],
  [
    'Q-107-2',
    'a catch-up of a pool with data after its sessions were lost gives Failed and does not repeat on every tick',
  ],
  [
    'Q-107-3',
    'a full read whose liveAccounts fails gives Failed and the next full read reads the pool again with no second WARN',
  ],
  ['Q-107-4', 'a change whose liveAccounts fails sends no live-account read'],
  ['Q-107-5', 'after a liveAccounts failure in a change the next call gets an empty lastAccounts and a build works'],
  ['Q-107-6', 'after a liveAccounts failure in a catch-up the next call gets an empty lastAccounts and a build works'],
  ['Q-107-7', 'after a liveAccounts failure in a full read the next call gets an empty lastAccounts and a build works'],
  ['Q-107-8', 'a catch-up answer below the held slot does nothing on a liveAccounts failure'],
  ['Q-107-9', 'one WARN per pool until the failure changes and a new failure after a build warns again'],
]

const EXISTING_RESULTS = [
  'solana-indexer/build/test-results/test/TEST-dexagg.solana.indexer.indexed.IndexedPoolsIntegrationTest.xml',
  'solana-indexer/build/test-results/test/TEST-dexagg.solana.indexer.indexed.IndexedPoolsAcceptanceIntegrationTest.xml',
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

function decode(text: string): string {
  return text
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
    .replace(/&amp;/g, '&')
}

function xmlNumber(xml: string, attribute: string): number {
  const match = xml.match(new RegExp(`\\b${attribute}="(\\d+)"`))
  return match ? Number(match[1]) : -1
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
const results = new Map<string, CaseResult>()
let buildCode = -1
let buildOutput = ''

test.beforeAll(() => {
  test.setTimeout(40 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  const runTests = checkout.gradle(':solana-indexer:test', '--tests', QA_CLASS, '--continue')
  gradleOutput = runTests.output
  const dir = join(checkout.dir, 'solana-indexer', 'build', 'test-results', 'test')
  let files: string[] = []
  try {
    files = readdirSync(dir)
  } catch {
    throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput, 120)}`)
  }
  const file = files.find((name) => name.includes('Qa107LiveAccountsFailureTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput, 120)}`)
  const xml = readFileSync(join(dir, file), 'utf8')
  for (const match of xml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(name.split(' ')[0], { status, detail: decode(body).slice(0, 4000) })
  }

  // The whole backend build, with QA's class in it and every existing test.
  const build = checkout.gradle('build')
  buildCode = build.code
  buildOutput = build.output
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput, 120)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-107-10 the two indexed-pool test classes pass in the whole backend build', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
  for (const path of EXISTING_RESULTS) {
    const xml = checkout!.readFile(path)
    const label = path.split('/').pop() ?? path
    expect(xmlNumber(xml, 'tests'), `${label} ran no test`).toBeGreaterThan(0)
    expect(xmlNumber(xml, 'failures'), xml).toBe(0)
    expect(xmlNumber(xml, 'errors'), xml).toBe(0)
    expect(xmlNumber(xml, 'skipped'), xml).toBe(0)
  }
})
