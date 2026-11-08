import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-73: quote speed test on a 10,000-pool market
// (SOLANADEXA-13 AC 10, NFR-1, architecture.md 5.6 point 5).
// This spec copies QA's Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with the `speedTest` task, and checks each scenario. It also runs the developer's
// speed test and checks that the normal `test` task leaves the speed tag out.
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
    source: 'Qa073QuoteSpeedTest.kt',
    target: 'app/src/test/kotlin/dexagg/app/web/qa073/Qa073QuoteSpeedTest.kt',
    module: 'app',
    className: 'dexagg.app.web.qa073.Qa073QuoteSpeedTest',
  },
]

const DEVELOPER_SPEED_TEST = 'SOLANADEXA-13 AC 10 p95 of 1000 quotes is below 500 ms'

const SCENARIOS: Array<[string, string]> = [
  ['Q-073-1', 'the market has 10000 pools, 3000 tokens and two hubs in 30 % of the pools'],
  ['Q-073-2', 'two builds with the same fixed seed give the same market'],
  ['Q-073-3', 'the pairs are 4 hub-hub-like, 3 hub to small and 3 small to small without a direct pool'],
  ['Q-073-4', 'SOLANADEXA-13 AC 10 p95 of 1000 HTTP quotes is below 500 ms'],
  ['Q-073-5', 'the developer speed test runs by :app:speedTest and passes with p50, p95 and p99'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
const results = new Map<string, CaseResult>()
const developerOutput = new Map<string, string>()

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
    args.push('--tests', qa.className)
  }
  const run = checkout.gradle(':app:speedTest', '--tests', 'dexagg.app.web.QuoteSpeedIntegrationTest', ...args, '--continue')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'app', 'build', 'test-results', 'speedTest')
  let files: string[] = []
  try {
    files = readdirSync(dir)
  } catch {
    return
  }
  for (const file of files.filter((name) => name.endsWith('.xml'))) {
    const reportXml = readFileSync(join(dir, file), 'utf8')
    const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
    for (const match of cases) {
      const name = decode(match[1])
      const body = decode(match[3] ?? '')
      const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
      const id = name.split(' ')[0]
      if (id.startsWith('Q-073-')) {
        results.set(id, { status, detail: body.slice(0, 4000) })
      } else if (name.includes(DEVELOPER_SPEED_TEST)) {
        results.set('Q-073-5', { status, detail: body.slice(0, 4000) })
        developerOutput.set('Q-073-5', name)
      }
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

test('Q-073-5 the speed test reports p50, p95 and p99', () => {
  expect(gradleOutput).toContain('p50 =')
  expect(gradleOutput).toContain('p95 =')
  expect(gradleOutput).toContain('p99 =')
  const p95 = gradleOutput.match(/p95 = ([\d.]+) ms/)
  expect(p95, `no p95 line; Gradle output:\n${tail(gradleOutput)}`).not.toBeNull()
  expect(Number(p95?.[1])).toBeLessThan(500)
})

test('Q-073-6 the normal test task leaves the speed tag out', () => {
  const check = checkout
  expect(check).toBeDefined()
  const run = check?.gradle(':app:test', '--tests', 'dexagg.app.web.QuoteSpeedIntegrationTest') as
    | { code: number; output: string }
    | undefined
  const output = run?.output ?? ''
  expect(run?.code, `the speed test must not run in :app:test; output:\n${tail(output)}`).not.toBe(0)
  expect(output).toContain('No tests found')
  let files: string[] = []
  try {
    files = readdirSync(join(check!.dir, 'app', 'build', 'test-results', 'test'))
  } catch {
    files = []
  }
  expect(files.filter((name) => name.includes('QuoteSpeedIntegrationTest'))).toHaveLength(0)
})
