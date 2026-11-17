import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-104: the balance reader keeps liquidity checks and sends the due checks
// together every 5 s (architecture.md 7.3, 7.5, 7.9). The reader has no HTTP API, so QA copies its Kotlin test
// class (qa-tests/) into a clean clone of the commit under test, runs it there with Gradle against the fake RPC
// server, the in-memory IndexStore, and a moved clock, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa104.Qa104LiquidityChecksTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-104-1', 'F-11 AC 4 a kept check of a stream change is made at 60 s and the next price round indexes the pool'],
  ['Q-104-2', 'changes at 10 s and 30 s give no read before 60 s and exactly one in 60 to 65 s'],
  ['Q-104-3', 'the first change after a quiet time gives its read within 5 s'],
  ['Q-104-4', 'changes of 30 pools within 5 s give one getMultipleAccounts call'],
  ['Q-104-5', 'a pool gets at most one liquidity check per 60 s however many changes come'],
  ['Q-104-6', 'only a pool with no spot price yet is a source candidate of a price round'],
  ['Q-104-7', 'a source candidate at exactly 1000 USD is named and one below is not'],
  ['Q-104-8', 'the spot price of a price source is updated at once without waiting for the check'],
  ['Q-104-9', 'the due checks go out in calls of at most 100 addresses'],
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

test.describe('kept liquidity checks', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa104/Qa104LiquidityChecksTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa104LiquidityChecksTest.kt'), 'utf8'),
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
