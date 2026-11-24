import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail, type RunResult } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-113: the start case of SOLANADEXA-11 AC 10 (PD-41) in the stream pool (the paid
// stream runs until the first free stream is live), and SOLANADEXA-11 AC 12 (automated tests cover the stream
// failover). The pool has no HTTP API for this, so QA drives it through its public Kotlin API: this spec copies QA's
// Kotlin test class into a clean clone of the commit under test, runs it there with Gradle against the fake stream
// servers, and checks the result of each scenario. The Developer's `StreamPoolIntegrationTest` runs in the same call,
// so Q-113-4 can check that its AC 10 (PD-41) test is there and passed. The whole build runs in the same clone
// afterwards, with QA's class in it.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa113StreamPoolStartIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa113/Qa113StreamPoolStartIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa113.Qa113StreamPoolStartIntegrationTest'
const DEV_CLASS = 'dexagg.solana.rpc.StreamPoolIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  [
    'Q-113-1',
    'F-11 AC 10 (PD-41) at start the paid session opens with the free sessions and is used while no free session is live',
  ],
  ['Q-113-2', 'F-11 AC 10 (PD-41) the first free session that is live closes the paid session while F2 is not live'],
  ['Q-113-3', 'F-11 AC 10 (PD-41) with both free sessions live the paid session stays closed over a probe interval'],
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
  const dir = join(checkout.dir, 'solana-rpc', 'build', 'test-results', 'test')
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
  gradleRun = checkout.gradle(':solana-rpc:test', '--tests', QA_CLASS, '--tests', DEV_CLASS, '--continue')
  results = new Map(readCases(checkout, 'Qa113StreamPoolStartIntegrationTest').map((result) => [result.id, result]))
  developerResults = readCases(checkout, 'StreamPoolIntegrationTest')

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

test('Q-113-4 SOLANADEXA-11 AC 12 the Developer test of the AC 10 start case is in StreamPoolIntegrationTest and passed', () => {
  const found = developerResults.find((result) => result.name.includes('AC 10 (PD-41)'))
  expect(found, `no test of AC 10 (PD-41) in StreamPoolIntegrationTest; Gradle output:\n${tail(gradleRun.output)}`).toBeDefined()
  expect(found?.status, found?.detail).toBe('passed')
})

test('Q-113-5 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
