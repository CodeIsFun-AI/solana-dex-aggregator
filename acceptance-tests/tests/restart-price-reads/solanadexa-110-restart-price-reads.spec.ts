import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-110: a restart sends no "New price" read for the tokens its step-3 price run
// priced (architecture.md 7.5, 7.8, 7.9; ADR-025). The indexer and the price runner have no HTTP API, so QA copies
// its Kotlin test class (qa-tests/) into a clean clone of the commit under test, runs it there with Gradle against the
// public Indexer, the fake RPC server, the IndexStore, and the public PriceRunner, and checks each scenario. The
// clone is thrown away.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa110.Qa110RestartPriceReadsTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-110-1', 'SOLANADEXA-11 AC 4 and AC 9 a restart step 3 sends no new price read for the token it priced from saved data'],
  ['Q-110-2', 'Technical after a crash the step-3 source candidate is read, and a token priced later gets its new price read'],
  ['Q-110-3', 'Technical the step-3 run names no newly priced token, but its source candidates and missing decimals'],
  ['Q-110-4', 'Technical an ordinary price run still names the token it prices as newly priced'],
  ['Q-110-5', 'SOLANADEXA-11 AC 3 and SOLANADEXA-12 AC 8 the step-3 run gives the same priced tokens and indexed set as an ordinary run'],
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

test.describe('restart step 3 sends no new price read', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa110/Qa110RestartPriceReadsTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa110RestartPriceReadsTest.kt'), 'utf8'),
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
