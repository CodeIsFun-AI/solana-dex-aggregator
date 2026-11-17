import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-86: the saver of the saved data (architecture.md 7.10, ADR-019).
// The saver has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle against the in-memory IndexStore, a store that fails, a moved clock, and the fake RPC
// server, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa086.Qa086SaverTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-086-1', 'F-11 AC 11 a pool found while the store fails is in the saved data after the store works, with no new pool'],
  ['Q-086-2', 'QA 025 a pool found while the store fails is saved by the next write of discovery'],
  ['Q-086-3', 'a removal that failed is written by a later write'],
  ['Q-086-4', '150000 pools found while the store fails are all saved once it works again'],
  ['Q-086-5', 'a pool removed and found again ends saved, a pool found and removed again ends not saved'],
  ['Q-086-6', 'last_discovery_at is not written while a pool, a flag, or an amount noted before it waits'],
  ['Q-086-7', 'a state key noted after a change during a pass waits for the next write'],
  ['Q-086-8', 'an indexed flag that failed is written by a later write'],
  ['Q-086-9', 'flush writes amounts too and returns false while the store fails and true after'],
  ['Q-086-10', 'a failed write logs one ERROR with the waiting counts and the first working write one INFO'],
  ['Q-086-11', 'no store call holds more than 1000 items'],
  ['Q-086-12', 'a note returns at once while a write is blocked in the store'],
  ['Q-086-13', 'after stop no write runs'],
  ['Q-086-14', '1500000 entries waiting to be saved stay under 500 MB'],
  ['Q-086-15', 'the amount and token notes save the newest data'],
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

test.describe('saver', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa086/Qa086SaverTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa086SaverTest.kt'), 'utf8'),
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
