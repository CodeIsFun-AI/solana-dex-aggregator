import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-65: the pool registry and the discovery scans.
// They have no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle against the fake RPC server and the in-memory IndexStore, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa065.Qa065DiscoveryTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-065-1', 'F-11 AC 1 pools of all five DEXes are in the registry and the saved data'],
  ['Q-065-2', 'F-11 AC 4 a new pool is in the registry after the stream event'],
  ['Q-065-3', 'F-11 AC 4 a new pool that the stream lost is in the registry after the next scan'],
  ['Q-065-4', 'F-11 AC 11 discovery makes only getProgramAccounts calls, one per DEX per round'],
  ['Q-065-5', 'Technical 1500000 entries stay under 500 MB'],
  ['Q-065-6', 'Technical a failed scan removes nothing when the provider is down'],
  ['Q-065-7', 'a pool seen in no scan is removed when all five scans worked'],
  ['Q-065-8', 'no removal while one DEX scan failed; the failed DEX is scanned again'],
  ['Q-065-9', 'last_discovery_at is saved after a complete round only'],
  ['Q-065-10', 'a pool seen in every one of 600 rounds is never removed'],
  ['Q-065-11', 'lookups by address and by mint, safe for many threads'],
  ['Q-065-12', 'the new pool hook gets each new pool once'],
  ['Q-065-13', 'the stream does not add an account that decodePool refuses'],
  ['Q-065-14', 'start runs rounds on its own thread, retries a failed DEX, runs every interval'],
  ['Q-065-15', 'a save error does not stop discovery and the waiting pools are saved by a later write'],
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

test.describe('registry and discovery', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa065/Qa065DiscoveryTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa065DiscoveryTest.kt'), 'utf8'),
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
