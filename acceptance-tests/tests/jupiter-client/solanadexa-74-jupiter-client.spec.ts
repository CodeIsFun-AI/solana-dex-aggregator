import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-74: the Jupiter client and route checks.
// They have no HTTP API, so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test,
// runs it there with Gradle against the public JupiterClient, the route checks and WireMock as Jupiter, and checks each scenario.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.jupiter.qa074.Qa074JupiterClientTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-074-1', 'F-15 AC 3 one hop route applies both limits'],
  ['Q-074-2', 'F-15 AC 3 two hop route applies both limits'],
  ['Q-074-3', 'F-15 AC 3 split route is returned and no split routes is not applied'],
  ['Q-074-4', 'F-15 AC 3 label outside FR1 labels is not applied and the quote is returned'],
  ['Q-074-5', 'F-15 AC 3 each of the five labels alone is applied'],
  ['Q-074-6', 'F-15 AC 3 one step with bps below 10000 is not no split'],
  ['Q-074-7', 'F-15 AC 5 every 400 sample is NotAvailable'],
  ['Q-074-8', 'F-15 AC 5 the 429 sample is NotAvailable'],
  ['Q-074-9', 'F-15 AC 5 429 500 and 502 with empty or HTML body are NotAvailable'],
  ['Q-074-10', 'F-15 AC 5 no answer within the time limit is NotAvailable'],
  ['Q-074-11', 'F-15 AC 5 a body that arrives too slowly is NotAvailable within the limit'],
  ['Q-074-12', 'F-15 AC 5 a fast answer within the limit is a Quote'],
  ['Q-074-13', 'F-15 AC 5 connection refused is NotAvailable'],
  ['Q-074-14', 'F-15 AC 5 a body that is not JSON is NotAvailable'],
  ['Q-074-15', 'F-15 AC 5 a 200 body that breaks rule 3 is NotAvailable'],
  ['Q-074-16', 'F-15 AC 5 a 200 body that breaks rule 4 is NotAvailable'],
  ['Q-074-17', 'F-15 AC 5 outAmount at the edges 0 and the 64 bit maximum is a Quote'],
  ['Q-074-18', 'F-15 AC 5 a 200 body that breaks rule 5 is NotAvailable'],
  ['Q-074-19', 'F-15 AC 5 a 200 body that breaks rule 6 is NotAvailable'],
  ['Q-074-20', 'Technical request has exactly the parameters of 8.5.1 and no key header when the key is empty'],
  ['Q-074-21', 'Technical a key is sent in the x-api-key header'],
  ['Q-074-22', 'Technical a V1 style step is read as 10000 bps'],
  ['Q-074-23', 'Technical percent 55.69 is read as 5569 bps'],
  ['Q-074-24', 'Technical the V1 split sample is read in order'],
  ['Q-074-25', 'Technical quote fields are read as given, unknown fields ignored'],
  ['Q-074-26', 'Technical no retry: a failed call makes exactly one request'],
  ['Q-074-27', 'Technical no retry after a time limit'],
  ['Q-074-28', 'Technical the key never appears in a log line'],
  ['Q-074-29', 'Technical logs are DEBUG only and show no time'],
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

test.describe('Jupiter client', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'jupiter/src/test/kotlin/dexagg/jupiter/qa074/Qa074JupiterClientTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa074JupiterClientTest.kt'), 'utf8'),
    )
    const run = checkout.gradle(':jupiter:test', '--tests', CLASS_NAME, '--continue')
    gradleOutput = run.output
    const dir = join(checkout.dir, 'jupiter', 'build', 'test-results', 'test')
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
