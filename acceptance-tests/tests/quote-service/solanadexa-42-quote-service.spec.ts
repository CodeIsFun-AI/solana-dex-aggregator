import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-42: quote service in the core (architecture.md 5.7). This is a core library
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
    source: 'Qa042QuoteServiceTest.kt',
    target: 'core/src/test/kotlin/dexagg/core/quote/qa042/Qa042QuoteServiceTest.kt',
    module: 'core',
    className: 'dexagg.core.quote.qa042.Qa042QuoteServiceTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-042-1', 'AC 6 found gives the best route and output'],
  ['Q-042-2', 'AC 6 amount zero gives AmountNotValid'],
  ['Q-042-3', 'AC 6 amount below zero gives AmountNotValid'],
  ['Q-042-4', 'AC 6 amount above max gives AmountNotValid'],
  ['Q-042-5', 'AC 6 exactly max is allowed and amounts above 64 bits are exact'],
  ['Q-042-6', 'AC 6 unknown input token gives TokenNotFound'],
  ['Q-042-7', 'AC 6 unknown output token gives TokenNotFound'],
  ['Q-042-8', 'AC 6 token address with other case is not found'],
  ['Q-042-9', 'AC 6 same known token gives SameToken'],
  ['Q-042-10', 'AC 6 no path gives NoRouteFound'],
  ['Q-042-11', 'AC 6 path longer than the hop limit gives NoRouteFound'],
  ['Q-042-12', 'AC 6 only old pools give DataTooOld, not NoRouteFound'],
  ['Q-042-13', 'AC 6 pool with no data time gives DataTooOld'],
  ['Q-042-14', 'AC 6 pool age equal to the limit is fresh, one ms more is old'],
  ['Q-042-15', 'AC 6 an old pool on one hop gives DataTooOld'],
  ['Q-042-16', 'AC 6 a fresh route is used even if an old pool gives more'],
  ['Q-042-17', 'AC 9 fresh pools that cannot take the amount give NotEnoughLiquidity'],
  ['Q-042-18', 'AC 9 a pool that cannot take the amount is never chosen'],
  ['Q-042-19', 'AC 9 not enough liquidity on the second hop'],
  ['Q-042-20', 'AC 9 old pools do not hide the fresh liquidity failure'],
  ['Q-042-21', 'AC 6 order same unknown token twice gives TokenNotFound, not SameToken'],
  ['Q-042-22', 'AC 6 order amount check comes before token checks'],
  ['Q-042-23', 'AC 6 order token check comes before SameToken for one unknown token'],
  ['Q-042-24', 'AC 6 order SameToken comes before route checks'],
  ['Q-042-25', 'AC 6 order NoRouteFound comes before DataTooOld'],
  ['Q-042-26', 'AC 6 order DataTooOld comes before NotEnoughLiquidity'],
  ['Q-042-27', 'AC 6 all seven outcomes are different values'],
  ['Q-042-28', 'AC 7 the service has one public quote function'],
  ['Q-042-29', 'the quote follows a new snapshot of the market store and the clock'],
  ['Q-042-30', 'data age of the route is within the limit and comes from the clock'],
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
