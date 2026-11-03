import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-67: the read queue.
// They have no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle against the public ReadQueue and a fake SolanaRpc, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa067.Qa067ReadQueueTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-067-1', 'F-11 AC 5 priority 1 goes in the next free slot before waiting priority 4 and 5'],
  ['Q-067-2', 'a call never holds more than 100 addresses or two priorities'],
  ['Q-067-3', 'priority 1, 2 and 4 calls hold the Clock address, priority 3 and 5 do not'],
  ['Q-067-4', 'the Clock address counts in the 100 limit'],
  ['Q-067-5', 'each address is in a call once and both callers get their accounts'],
  ['Q-067-6', 'items with different data slices are never in the same call'],
  ['Q-067-7', 'at most read-concurrency calls are in flight with a slow server'],
  ['Q-067-8', 'a call that fails with NoProviderAvailable is sent again at the same priority'],
  ['Q-067-10', 'a single item is sent after about 200 ms and not at once'],
  ['Q-067-11', 'a full call is sent without waiting for 200 ms'],
  ['Q-067-12', 'priority 1 and 2 work is never dropped under load'],
  ['Q-067-13', 'the callback gets context slot, received time, and accounts in order'],
  ['Q-067-14', 'stop ends the workers, waiting items get a failure, no call after'],
  ['Q-067-15', 'a callback that throws does not stop the queue'],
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

test.describe('read queue', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa067/Qa067ReadQueueTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa067ReadQueueTest.kt'), 'utf8'),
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
