import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-105: after each refresh of an indexed pool the registry holds the priced vault
// amounts of that refresh and, for a price source, its new spot price (architecture.md 7.4, 7.6, 7.10). The indexed
// pools part has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under
// test, runs it there with Gradle against the fake RPC server, a fake DEX adapter, the in-memory IndexStore, and a
// moved clock, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa105.Qa105IndexedRegistryDataTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-105-1', 'SOLANADEXA-11 AC 4 a pool whose priced vault falls below the limit leaves the set with no liquidity check'],
  ['Q-105-2', 'a change puts the priced vault amounts and the read time of its refresh'],
  ['Q-105-3', 'a catch-up puts the priced vault amounts and the read time of its refresh'],
  ['Q-105-4', 'a full read puts the priced vault amounts and the read time of its refresh'],
  ['Q-105-5', 'the amount of a vault whose token has no price is not put'],
  ['Q-105-6', 'a constant-product price source follows its last refresh'],
  ['Q-105-7', 'a concentrated price source follows its last refresh'],
  ['Q-105-8', 'a pool with no spot price gets none'],
  ['Q-105-9', 'a refresh whose build fails still puts its amounts'],
  ['Q-105-10', 'the saver writes the amounts after flush and the part writes nothing itself'],
  ['Q-105-11', 'a missing vault account clears its amount'],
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

test.describe('indexed pool vault amounts and spot prices', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa105/Qa105IndexedRegistryDataTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa105IndexedRegistryDataTest.kt'), 'utf8'),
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
