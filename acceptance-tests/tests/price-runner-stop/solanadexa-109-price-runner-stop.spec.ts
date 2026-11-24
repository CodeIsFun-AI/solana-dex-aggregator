import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-109: the price runner's start() after its stop() starts nothing
// (architecture.md 7.1, 7.8). The price runner has no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a
// clean clone of the commit under test, runs it there with Gradle against the public PriceRunner, and checks each
// scenario. The clone is thrown away.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa109.Qa109PriceRunnerTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-109-1', 'Technical stop then start: no price run in the next schedule periods'],
  ['Q-109-2', 'Technical start then stop: no price run after stop returns'],
  ['Q-109-3', 'Technical a stop while a start on another thread runs leaves no schedule running'],
  ['Q-109-4', 'Technical a start after a stop of a started runner starts nothing'],
  ['Q-109-5', 'Technical runOnce stays as it is'],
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

test.describe('price runner stop and start', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa109/Qa109PriceRunnerTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa109PriceRunnerTest.kt'), 'utf8'),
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
