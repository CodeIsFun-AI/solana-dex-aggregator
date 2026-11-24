import { expect, test } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail, type RunResult } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-108: the publisher logs a missing token data by architecture.md 7.7 "Token data"
// (technical-standards.md 6). A built pool's missing token logs WARN, once per token; a pool with no build yet logs
// DEBUG only. In both cases the pool stays out of the snapshot until the token data is there. The publisher has no
// HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test and runs it
// there with Gradle. The Developer's `PublisherTest` runs in the same call, so Q-108-7 can check that the tests of
// SOLANADEXA-70 (and this task) still pass. The whole backend build runs in the same clone afterwards.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa108PublisherLogLevelTest.kt')
const QA_TARGET = 'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa108/Qa108PublisherLogLevelTest.kt'
const QA_CLASS = 'dexagg.solana.indexer.qa108.Qa108PublisherLogLevelTest'
const DEV_CLASS = 'dexagg.solana.indexer.publish.PublisherTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-108-1', 'a built pool with a missing token is left out and logs one WARN line once'],
  ['Q-108-2', 'a saved pool with a missing token is left out and logs no WARN line'],
  ['Q-108-3', 'a saved pool is in the next snapshot once the token data is there'],
  ['Q-108-4', 'a built pool is in the next snapshot once the token data is there'],
  ['Q-108-5', 'a token missing first for a saved pool and then for a built pool gives the WARN line'],
  ['Q-108-6', 'the other token of a left-out pool is not in the snapshot unless another pool holds it'],
]

interface CaseResult {
  name: string
  id: string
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

/** Reads the test cases of the report file whose name holds [className], from the test results of a clone. */
function readCases(checkout: CleanCheckout, className: string): CaseResult[] {
  const dir = join(checkout.dir, 'solana-indexer', 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes(className))
  if (!file) throw new Error(`no test report for ${className}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  const results: CaseResult[] = []
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.push({ name, id: name.split(' ')[0], status, detail: decode(body).slice(0, 4000) })
  }
  return results
}

let checkout: CleanCheckout | undefined
let gradleRun: RunResult = { code: -1, output: '' }
let results = new Map<string, CaseResult>()
let developerResults: CaseResult[] = []
let buildCode = -1
let buildOutput = ''

test.beforeAll(() => {
  test.setTimeout(60 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  gradleRun = checkout.gradle(':solana-indexer:test', '--tests', QA_CLASS, '--tests', DEV_CLASS, '--continue')
  results = new Map(readCases(checkout, 'Qa108PublisherLogLevelTest').map((result) => [result.id, result]))
  developerResults = readCases(checkout, 'PublisherTest')

  // The whole backend build, with QA's class in it and every existing test.
  const build = checkout.gradle('build')
  buildCode = build.code
  buildOutput = build.output
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleRun.output)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

// Q-108-7: the tests of SOLANADEXA-70 still pass, and the Developer's tests of this task pass too.
test('Q-108-7 the tests of SOLANADEXA-70 and of this task still pass', () => {
  expect(developerResults.length, `no test cases in PublisherTest; Gradle output:\n${tail(gradleRun.output)}`).toBeGreaterThanOrEqual(9)
  const failed = developerResults.filter((result) => result.status !== 'passed')
  expect(failed.map((result) => result.name), JSON.stringify(failed.map((result) => result.detail))).toEqual([])
})

// Q-108-8: technical criterion — the branch changes nothing in `core`.
test('Q-108-8 the branch changes nothing in core', () => {
  const root = join(__dirname, '..', '..', '..')
  const base = execFileSync('git', ['merge-base', 'main', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()
  const changed = execFileSync('git', ['diff', '--name-only', `${base}..HEAD`], { cwd: root, encoding: 'utf8' })
    .split('\n')
    .filter((line) => line.length > 0)
  const coreChanges = changed.filter((file) => file.startsWith('core/'))
  expect(coreChanges, `core changed: ${coreChanges.join(', ')}`).toEqual([])
})

test('Q-108-9 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
