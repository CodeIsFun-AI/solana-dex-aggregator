import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-66: the price book, liquidity, and the indexed set.
// They have no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle against the public PriceRunner and the in-memory IndexStore, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa066.Qa066PriceBookTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-066-1', 'F-11 AC 2 only a pool above the limit is indexed'],
  ['Q-066-2', 'F-11 AC 2 a pool that crosses the limit joins and then leaves and the runner reports it'],
  ['Q-066-3', 'F-11 AC 7 the 7_4 example gives 3827_20 USD and is not indexed'],
  ['Q-066-4', 'F-11 AC 7 a pool where no token has a price has liquidity 0 and is not indexed'],
  ['Q-066-5', 'F-11 AC 6 no public type of the price package gives a price'],
  ['Q-066-6', 'Technical a token priced in round 2 keeps that price when a round 3 path exists'],
  ['Q-066-7', 'Technical a source pool below 1000 USD is not used'],
  ['Q-066-8', 'Technical the deepest source pool gives the price'],
  ['Q-066-9', 'the price uses the decimals of both tokens in both pool directions'],
  ['Q-066-10', 'unknown decimals give no price and no crash and are reported'],
  ['Q-066-11', 'Technical computing 1_5 million made-up pools takes less than 5 seconds'],
  ['Q-066-12', 'start runs the computation on its own and again after the interval'],
  ['Q-066-13', 'a listener that throws does not stop the runs'],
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

test.describe('price book', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa066/Qa066PriceBookTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa066PriceBookTest.kt'), 'utf8'),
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
