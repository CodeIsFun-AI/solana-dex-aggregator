import { expect, test } from '@playwright/test'
import { existsSync, readdirSync, readFileSync, statSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, REPO_ROOT, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-106: the fake stream sends the answer to a subscribe request before any
// notification of that subscription (architecture.md 4.4, fixed detail "Order of an answer and notifications").
// The fake server has no HTTP API for this order, so QA drives it the way a test uses it: this spec copies QA's
// Kotlin test class into a clean clone of the commit under test and runs it there with Gradle, next to plain JDK
// WebSocket clients. It also checks that the tests find the fault on the old StreamHub, that the existing tests of
// the module did not change, and that the whole build passes.
//
// Scenarios (from the task's technical acceptance criteria):
//   Q-106-1  In UP, with another thread changing the slot with no pause, the answer to slotSubscribe comes before
//            its first slotNotification on every connection, and every slotNotification carries its id.
//   Q-106-2  The same in DROP.
//   Q-106-3  With other threads putting a matching account with no pause, the answer to programSubscribe comes
//            before its first programNotification on every connection, and every programNotification carries its id.
//   Q-106-4  In SILENT a slot subscription gets no answer, and gets slot notifications after the mode is UP again.
//   Q-106-5  The same order tests pass again in a fresh run, with no failure.
//   Q-106-6  The existing tests of test-support:fake-rpc did not change.
//   Q-106-7  The tests find the fault: on the old StreamHub (the merge base with main) the order tests fail.
//   Q-106-8  ./gradlew build --rerun-tasks passes with every test.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa106AnswerBeforeNotificationsIntegrationTest.kt')
const QA_TARGET = 'test-support/fake-rpc/src/test/kotlin/dexagg/testsupport/fakerpc/qa106/Qa106AnswerBeforeNotificationsIntegrationTest.kt'
const QA_CLASS = 'dexagg.testsupport.fakerpc.qa106.Qa106AnswerBeforeNotificationsIntegrationTest'
const ORDER_TEST_SOURCE = 'test-support/fake-rpc/src/test/kotlin/dexagg/testsupport/fakerpc/StreamOrderIntegrationTest.kt'
const TEST_DIR = 'test-support/fake-rpc/src/test/kotlin/dexagg/testsupport/fakerpc'
const HUB = 'test-support/fake-rpc/src/main/kotlin/dexagg/testsupport/fakerpc/StreamHub.kt'

// The QA class is run once, then again in a fresh JVM: a fault that shows at random must not pass twice.
const QA_RUNS = 2
// The old StreamHub is probed several times: the fault is a race, so one run might miss it.
const PROBE_RUNS = 3

const SCENARIOS: Array<[string, string]> = [
  ['Q-106-1', 'in UP the answer to slotSubscribe comes before its first slotNotification while the slot changes'],
  ['Q-106-2', 'in DROP the answer to slotSubscribe comes before its first slotNotification while the slot changes'],
  ['Q-106-3', 'the answer to programSubscribe comes before its first programNotification while accounts are put'],
  ['Q-106-4', 'a slot subscription asked for in SILENT gets no answer and gets slot notifications when UP again'],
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

function readResults(
  root: string,
  className: string,
): Map<string, CaseResult> {
  const dir = join(root, 'test-support', 'fake-rpc', 'build', 'test-results', 'test')
  if (!existsSync(dir)) throw new Error(`no test results in ${dir}`)
  const file = readdirSync(dir).find((name) => name.includes(className))
  if (!file) throw new Error(`no QA test report for ${className}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const results = new Map<string, CaseResult>()
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 6000) })
  }
  return results
}

function xmlNumber(xml: string, attribute: string): number {
  const match = xml.match(new RegExp(`\\b${attribute}="(\\d+)"`))
  return match ? Number(match[1]) : -1
}

/** The test result folders of the backend modules of a checkout. */
function resultDirs(root: string): string[] {
  const modules = ['app', 'core', 'solana-rpc', 'solana-dex', 'solana-indexer', 'jupiter', 'test-support/fake-rpc']
  return modules.map((module) => join(root, module, 'build', 'test-results', 'test')).filter((dir) => existsSync(dir) && statSync(dir).isDirectory())
}

/** All tests of a checkout, with their failures and errors, summed over the modules. */
function countResults(root: string): { files: number; tests: number; failures: number; errors: number } {
  let files = 0
  let tests = 0
  let failures = 0
  let errors = 0
  for (const dir of resultDirs(root)) {
    for (const file of readdirSync(dir).filter((name) => name.endsWith('.xml'))) {
      const xml = readFileSync(join(dir, file), 'utf8').slice(0, 4000)
      files += 1
      tests += xmlNumber(xml, 'tests')
      failures += xmlNumber(xml, 'failures')
      errors += xmlNumber(xml, 'errors')
    }
  }
  return { files, tests, failures, errors }
}

let checkout: CleanCheckout | undefined
let qaRuns: Map<string, CaseResult>[] = []
let qaOutput = ''
let repeatPassed = false
let repeatDetail = ''
let unchangedTestFiles = ''
let unchangedDiff = ''
let buildCode = -1
let buildOutput = ''
let buildCounts = { files: 0, tests: 0, failures: 0, errors: 0 }
let probeRuns: { failed: boolean; broken: string }[] = []
let probeOutput = ''

test.beforeAll(() => {
  test.setTimeout(55 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))

  // Q-106-1 to Q-106-4: the QA class, run more than once in a fresh JVM.
  for (let runIndex = 0; runIndex < QA_RUNS; runIndex++) {
    const result = checkout.gradle(':test-support:fake-rpc:cleanTest', ':test-support:fake-rpc:test', '--tests', QA_CLASS, '--continue')
    qaOutput = result.output
    qaRuns.push(readResults(checkout.dir, 'Qa106AnswerBeforeNotificationsIntegrationTest'))
  }

  // Q-106-5: every scenario of the second fresh run passed.
  const second = qaRuns[1] ?? new Map<string, CaseResult>()
  repeatPassed = SCENARIOS.every(([id]) => second.get(id)?.status === 'passed')
  repeatDetail = SCENARIOS.map(([id]) => `${id}=${second.get(id)?.status ?? 'missing'}`).join(', ')

  // Q-106-6: the existing tests of the module are exactly as they were before this task.
  const base = run('git', ['merge-base', 'HEAD', 'main'], REPO_ROOT).output.trim().split('\n')[0]
  const diff = run('git', ['diff', '--name-only', base, 'HEAD', '--', TEST_DIR], checkout.dir)
  unchangedTestFiles = diff.output.trim()
  unchangedDiff = diff.output

  // Q-106-8: the whole build, including QA's class and every existing test.
  const build = checkout.gradle('build', '--rerun-tasks')
  buildCode = build.code
  buildOutput = build.output
  buildCounts = countResults(checkout.dir)

  // Q-106-7: the merge-base StreamHub (the old version, without the fix) must make the order tests fail.
  const oldHub = run('git', ['show', `${base}:${HUB}`], checkout.dir)
  if (oldHub.code !== 0) throw new Error(`cannot read the old StreamHub: ${oldHub.output}`)
  checkout.writeFile(HUB, oldHub.output)
  for (let probe = 0; probe < PROBE_RUNS; probe++) {
    const result = checkout.gradle(':test-support:fake-rpc:cleanTest', ':test-support:fake-rpc:test', '--tests', QA_CLASS, '--continue')
    probeOutput = result.output
    const results = readResults(checkout.dir, 'Qa106AnswerBeforeNotificationsIntegrationTest')
    const failed = [...results.values()].some((caseResult) => caseResult.status === 'failed')
    const broken = [...results.values()]
      .map((caseResult) => caseResult.detail)
      .filter((detail) => detail.includes('broke the order'))
      .join(' ')
    probeRuns.push({ failed, broken })
  }
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = qaRuns[0]?.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(qaOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-106-5 the same order tests pass again in a fresh run', () => {
  expect(repeatPassed, repeatDetail).toBe(true)
})

test('Q-106-6 the existing tests of test-support:fake-rpc did not change', () => {
  const lines = unchangedTestFiles.split('\n').filter((line) => line.length > 0)
  expect(lines, `changed test files:\n${unchangedDiff}`).toEqual([ORDER_TEST_SOURCE])
})

test('Q-106-8 ./gradlew build --rerun-tasks passes with every test', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
  expect(buildCounts.failures, JSON.stringify(buildCounts)).toBe(0)
  expect(buildCounts.errors, JSON.stringify(buildCounts)).toBe(0)
  expect(buildCounts.tests, JSON.stringify(buildCounts)).toBeGreaterThan(800)
})

test('Q-106-7 the order tests find the fault on the old StreamHub', () => {
  const failedRuns = probeRuns.filter((run) => run.failed).length
  expect(
    failedRuns,
    `${failedRuns} of ${PROBE_RUNS} probe runs failed on the old StreamHub; Gradle output:\n${tail(probeOutput)}`,
  ).toBeGreaterThan(0)
})
