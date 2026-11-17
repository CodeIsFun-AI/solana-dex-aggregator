import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-103: the sweep reads each vault once, in full calls (architecture.md 7.5, 7.6).
// The reader has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under
// test, runs it there with Gradle against the fake RPC server, the registry, and a moved clock, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa103.Qa103BalanceReaderTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-103-1', 'Technical the sweep reads each anchored AMM and CPMM vault once, through the token-account calls'],
  ['Q-103-2', 'Technical a failed token-account call is tried again after the clock moves one minute'],
  ['Q-103-3', 'Technical stop during the retry wait lets the first pass return'],
  ['Q-103-4', 'Technical every sweep call holds 100 addresses except the last call of each kind'],
  ['Q-103-5', 'Technical the sweep sends at most one call above the even rate at any moment'],
  ['Q-103-6', 'Technical the sweep scans the token accounts once per sweep and starts again after the sweep time'],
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

test.describe('balance reader sweep', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa103/Qa103BalanceReaderTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa103BalanceReaderTest.kt'), 'utf8'),
    )
    const run = checkout.gradle(':solana-indexer:test', '--tests', CLASS_NAME, '--continue')
    gradleOutput = run.output
    const dir = join(checkout.dir, 'solana-indexer', 'build', 'test-results', 'test')
    let files: string[] = []
    try {
      files = readdirSync(dir)
    } catch {
      return
    }
    const file = files.find((name) => name.includes(CLASS_NAME))
    if (!file) return
    const xml = readFileSync(join(dir, file), 'utf8')
    for (const match of xml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
      const name = decode(match[1])
      const body = match[3] ?? ''
      const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
      results.set(name.split(' ')[0], { status, detail: decode(body).slice(0, 4000) })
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
})
