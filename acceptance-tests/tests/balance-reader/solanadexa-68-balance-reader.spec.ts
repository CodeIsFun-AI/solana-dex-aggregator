import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-68: the balance reader (architecture.md 7.5).
// The reader has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under
// test, runs it there with Gradle against the fake RPC server (HTTP and stream), the saver with a recording
// IndexStore, and a moved clock, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa068.Qa068BalanceReaderTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-068-1', 'F-11 AC 2 the first pass indexes exactly the pools above the limit'],
  ['Q-068-2', 'F-11 AC 4 a stream change of the pool account adds a pool above the limit and removes it below'],
  ['Q-068-3', 'F-11 AC 7 vaults of tokens with no price are never read'],
  ['Q-068-4', 'F-11 AC 11 the balance reader calls only the RPC provider'],
  ['Q-068-5', 'Technical a pool gets at most one liquidity check per 60 s however many changes come'],
  ['Q-068-6', 'Technical the sweep spreads its reads over the sweep time and scans the token accounts once per sweep'],
  ['Q-068-7', 'Technical the balance reader writes no IndexStore data and flush saves the amounts and mint data'],
  ['Q-068-8', 'Technical the first pass and the sweep take their mints from the anchor list they are given'],
  ['Q-068-9', '7_5 a token that gets a price for the first time has its vaults read in all pools'],
  ['Q-068-10', '7_5 the first pass tells when it ended and runs once'],
  ['Q-068-11', '7_5 a token account from getTokenAccountsByOwner that is not a known vault is ignored'],
  ['Q-068-12', '7_5 mint data is read once per token when first needed'],
  ['Q-068-13', '7_3 a new pool gets a liquidity check'],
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

test.describe('balance reader', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa068/Qa068BalanceReaderTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa068BalanceReaderTest.kt'), 'utf8'),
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
