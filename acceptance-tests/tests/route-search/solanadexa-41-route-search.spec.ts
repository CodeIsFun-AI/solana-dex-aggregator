import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-41: route search in the core (architecture.md 5.6). This is a core library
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
    source: 'Qa041RouteSearchTest.kt',
    target: 'core/src/test/kotlin/dexagg/core/search/qa041/Qa041RouteSearchTest.kt',
    module: 'core',
    className: 'dexagg.core.search.qa041.Qa041RouteSearchTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-041-1', 'AC 1: best route with 1 hop'],
  ['Q-041-2', 'AC 1: best route with 2 hops'],
  ['Q-041-3', 'AC 1: best route with 3 hops'],
  ['Q-041-4', 'AC 1: amounts above 64 bits are exact'],
  ['Q-041-5', 'AC 2: search takes no network fee input'],
  ['Q-041-6', 'AC 3: limit 1 uses only direct pools'],
  ['Q-041-7', 'AC 3: limit 2 never gives 3 hops'],
  ['Q-041-8', 'AC 3: only path longer than the limit gives no path'],
  ['Q-041-9', 'AC 4: old pool is never used even if it gives more'],
  ['Q-041-10', 'AC 4: age equal to the limit is fresh, one ms more is old'],
  ['Q-041-11', 'AC 4: pool with no data time is never used'],
  ['Q-041-12', 'AC 4: an old pool on one hop blocks that path'],
  ['Q-041-13', 'AC 4: no fresh path and no path at all give different results'],
  ['Q-041-14', 'AC 4: old pools count for no path, not for the limit'],
  ['Q-041-15', 'AC 5: data age is the oldest age of the route'],
  ['Q-041-16', 'AC 5: data age at the limit is within the limit'],
  ['Q-041-17', 'AC 5: data age counts only the chosen route'],
  ['Q-041-18', 'AC 8: a pool fee changes the choice'],
  ['Q-041-19', 'AC 8: the fee on one hop is in the route output'],
  ['Q-041-20', 'AC 9: a pool with not enough liquidity is skipped'],
  ['Q-041-21', 'AC 9: a path that cannot take the amount is not chosen'],
  ['Q-041-22', 'AC 9: fresh paths that cannot take the amount give their own result'],
  ['Q-041-23', 'AC 9: the four results are different'],
  ['Q-041-24', 'rule 3: equal output goes to fewer hops'],
  ['Q-041-25', 'rule 3: equal output and hops go to addresses in text order'],
  ['Q-041-26', 'rule 3: two-hop paths compare addresses hop by hop'],
  ['Q-041-27', 'technical: no token twice in a path'],
  ['Q-041-28', 'technical: no token twice in random snapshots'],
  ['Q-041-29', 'technical: same as checking every path on 300 random snapshots'],
  ['Q-041-30', 'technical: speed budget under 300 ms'],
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
