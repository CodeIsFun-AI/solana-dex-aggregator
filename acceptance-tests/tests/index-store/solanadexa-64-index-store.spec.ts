import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-64: the IndexStore on PostgreSQL, the solana-indexer module and its border check.
// The store has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle (Testcontainers postgres:18), and checks each scenario. The border scenarios change only
// the build files of a throwaway clone, as a project member would.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.app.store.qa064.Qa064IndexStoreIntegrationTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-064-1', 'F-11 AC 11 pools saved before a restart are loaded after it with every field'],
  ['Q-064-2', 'F-12 AC 8 tokens saved before a restart are loaded after it with symbol and decimals'],
  ['Q-064-3', 'Technical 100000 pools are saved and loaded through the consumer'],
  ['Q-064-4', 'loadPools gives rows to the consumer while the query runs, an early failure of the consumer stops it'],
  ['Q-064-5', 'savePools inserts and updates by address, also over the batch limit'],
  ['Q-064-6', 'removePools deletes only the named pools, unknown addresses are ignored'],
  ['Q-064-7', 'saveAmounts changes amounts and read time only, unknown addresses are ignored, null clears'],
  ['Q-064-8', 'setIndexed sets the flag both ways for the named pools only'],
  ['Q-064-9', 'saveTokens inserts and updates by mint, also over the batch limit'],
  ['Q-064-10', 'state keys read and write, an unknown key is null, a write replaces'],
  ['Q-064-11', 'Flyway made the three tables in schema dexagg with the columns of 7.10'],
  ['Q-064-12', 'a database failure is an IndexStoreException with no connection detail'],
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

test.describe('store on PostgreSQL', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'app/src/test/kotlin/dexagg/app/store/qa064/Qa064IndexStoreIntegrationTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa064IndexStoreIntegrationTest.kt'), 'utf8'),
    )
    const run = checkout.gradle(':app:test', '--tests', CLASS_NAME, '--continue')
    gradleOutput = run.output
    const dir = join(checkout.dir, 'app', 'build', 'test-results', 'test')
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

test.describe('border check', () => {
  test('Q-064-13 Technical solana-indexer using app fails the build with the border message', () => {
    const c = new CleanCheckout()
    try {
      c.addDependencies('solana-indexer', 'implementation(project(":app"))')
      const r = c.gradle(':solana-indexer:compileKotlin')
      expect(r.code, tail(r.output)).not.toBe(0)
      expect(r.output).toContain("Module ':solana-indexer' must not depend on module ':app'")
      expect(r.output).toContain('architecture.md 2.2')
      expect(r.output).not.toContain('Circular dependency')
    } finally {
      c.remove()
    }
  })

  test('Q-064-14 Technical solana-indexer using jupiter fails the build with the border message', () => {
    const c = new CleanCheckout()
    try {
      // The module jupiter is not built yet, so the clone gets an empty one, only to test the rule.
      c.writeFile('settings.gradle.kts', c.readFile('settings.gradle.kts').replace('"app",', '"app",\n    "jupiter",'))
      c.writeFile('jupiter/build.gradle.kts', '')
      c.addDependencies('solana-indexer', 'implementation(project(":jupiter"))')
      const r = c.gradle(':solana-indexer:compileKotlin')
      expect(r.code, tail(r.output)).not.toBe(0)
      expect(r.output).toContain("Module ':solana-indexer' must not depend on module ':jupiter'")
      expect(r.output).toContain('architecture.md 2.2')
    } finally {
      c.remove()
    }
  })

  test('Q-064-15 Technical solana-indexer using core, solana-rpc and solana-dex builds', () => {
    const c = new CleanCheckout()
    try {
      const r = c.gradle(':solana-indexer:compileKotlin', ':solana-indexer:compileTestKotlin')
      expect(r.code, tail(r.output)).toBe(0)
      expect(c.readFile('solana-indexer/build.gradle.kts')).not.toMatch(/project\(":(app|jupiter)"\)/)
    } finally {
      c.remove()
    }
  })
})
