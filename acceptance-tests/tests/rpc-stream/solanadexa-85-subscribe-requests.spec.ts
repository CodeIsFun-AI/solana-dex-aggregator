import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-85: the fake stream keeps its subscribe requests, and the tests of the
// session's requests (architecture.md 4.4 row "Kept requests", 4.5, NFR-2).
// Neither module has an HTTP API for this, so QA drives them through their public Kotlin API: this spec copies QA's
// Kotlin test classes into a clean clone of the commit under test, runs them there with Gradle against the fake
// stream server, and checks the result of each scenario. The whole build runs in the same clone.

test.describe.configure({ mode: 'serial' })

const SESSION_SOURCE = join(__dirname, 'qa-tests', 'Qa085SubscribeRequestsIntegrationTest.kt')
const SESSION_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa085/Qa085SubscribeRequestsIntegrationTest.kt'
const SESSION_CLASS = 'dexagg.solana.rpc.qa085.Qa085SubscribeRequestsIntegrationTest'

const FAKE_SOURCE = join(__dirname, '..', 'fake-rpc', 'qa-tests', 'Qa085StreamRequestsIntegrationTest.kt')
const FAKE_TARGET = 'test-support/fake-rpc/src/test/kotlin/dexagg/testsupport/fakerpc/qa085/Qa085StreamRequestsIntegrationTest.kt'
const FAKE_CLASS = 'dexagg.testsupport.fakerpc.qa085.Qa085StreamRequestsIntegrationTest'

const SESSION_SCENARIOS: Array<[string, string]> = [
  ['Q-085-1', 'the session sends one programSubscribe per program with encoding, commitment and the filters as given, and one slotSubscribe'],
  ['Q-085-2', 'the exact request check fails when encoding or commitment is removed or a filter value changes'],
]

const FAKE_SCENARIOS: Array<[string, string]> = [
  ['Q-085-3', 'kept requests keep method and params in the order received from every connection also in SILENT'],
  ['Q-085-4', 'reading gives a copy that a later request does not change and clearing empties the kept requests'],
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
  checkout: CleanCheckout,
  moduleDir: string,
  className: string,
  runOutput: string,
): Map<string, CaseResult> {
  const dir = join(checkout.dir, moduleDir, 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes(className))
  if (!file) throw new Error(`no QA test report for ${className}; Gradle output:\n${tail(runOutput)}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const results = new Map<string, CaseResult>()
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 4000) })
  }
  return results
}

let checkout: CleanCheckout | undefined
let sessionOutput = ''
let fakeOutput = ''
let sessionResults = new Map<string, CaseResult>()
let fakeResults = new Map<string, CaseResult>()
let buildCode = -1
let buildOutput = ''

test.beforeAll(() => {
  test.setTimeout(30 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(SESSION_TARGET, readFileSync(SESSION_SOURCE, 'utf8'))
  checkout.writeFile(FAKE_TARGET, readFileSync(FAKE_SOURCE, 'utf8'))

  const session = checkout.gradle(':solana-rpc:test', '--tests', SESSION_CLASS, '--continue')
  sessionOutput = session.output
  sessionResults = readResults(checkout, 'solana-rpc', 'Qa085SubscribeRequestsIntegrationTest', sessionOutput)

  const fake = checkout.gradle(':test-support:fake-rpc:test', '--tests', FAKE_CLASS, '--continue')
  fakeOutput = fake.output
  fakeResults = readResults(checkout, 'test-support/fake-rpc', 'Qa085StreamRequestsIntegrationTest', fakeOutput)

  // The whole build, including QA's two classes and every existing test.
  const build = checkout.gradle('build')
  buildCode = build.code
  buildOutput = build.output
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SESSION_SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = sessionResults.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(sessionOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

for (const [id, title] of FAKE_SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = fakeResults.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(fakeOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-085-5 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
