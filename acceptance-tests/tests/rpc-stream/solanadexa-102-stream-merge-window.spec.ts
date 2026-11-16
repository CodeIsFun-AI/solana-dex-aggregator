import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-102: the stream pool forgets merged addresses after a 10-minute merge window
// (architecture.md 4.7 rule 5, ADR-023, NFR-2). The pool has no HTTP API for this, so QA drives it through its public
// Kotlin API: this spec copies QA's Kotlin test class into a clean clone of the commit under test and runs it there
// with Gradle against the fake stream servers, then runs the whole backend build in the same clone.
//
// Q-102-1 and Q-102-8 come from the task's acceptance criteria that the play tests cannot show: the existing stream
// pool tests pass unchanged, and ./gradlew build passes with a moved clock and no fixed sleeps.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa102StreamMergeWindowIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa102/Qa102StreamMergeWindowIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa102.Qa102StreamMergeWindowIntegrationTest'
const EXISTING_TEST = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/StreamPoolIntegrationTest.kt'
const EXISTING_RESULTS = 'solana-rpc/build/test-results/test/TEST-dexagg.solana.rpc.StreamPoolIntegrationTest.xml'

const SCENARIOS: Array<[string, string]> = [
  ['Q-102-2', 'a change sent by both sessions reaches the listener once and an older slot is dropped'],
  ['Q-102-3', 'a change at 9 minutes 59 seconds is dropped and at 10 minutes is passed on'],
  ['Q-102-4', 'a newer change renews the address and moves the end of its window'],
  ['Q-102-5', 'the pool remembers only the addresses of the last 11 minutes'],
  ['Q-102-6', 'the removal starts no thread of its own'],
  ['Q-102-7', 'the listener is never called while the pool lock is held'],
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
  const runTests = checkout.gradle(':solana-rpc:test', '--tests', QA_CLASS, '--continue')
  gradleOutput = runTests.output
  const dir = join(checkout.dir, 'solana-rpc', 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes('Qa102StreamMergeWindowIntegrationTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput)}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 4000) })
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
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-102-1 the existing stream pool tests pass unchanged', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)

  // The existing test file of SOLANADEXA-61 is exactly as it was before this task's commit.
  const diff = run('git', ['diff', '--name-only', 'HEAD~1', 'HEAD', '--', EXISTING_TEST], checkout!.dir)
  expect(diff.code, diff.output).toBe(0)
  expect(diff.output.trim(), `the existing stream pool test changed: ${diff.output}`).toBe('')

  // And those tests ran and passed in the whole build.
  const xml = checkout!.readFile(EXISTING_RESULTS)
  expect(xmlNumber(xml, 'tests'), xml).toBeGreaterThan(0)
  expect(xmlNumber(xml, 'failures'), xml).toBe(0)
  expect(xmlNumber(xml, 'errors'), xml).toBe(0)
})

test('Q-102-8 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
