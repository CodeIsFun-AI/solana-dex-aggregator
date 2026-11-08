import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-81: the time limit rule of architecture.md 4.1 in the service
// (SOLANADEXA-11 AC 1, calls part). The service starts from the owner's settings with a fake RPC provider
// in mode HANG, so each call can only end at its own time limit. This spec copies QA's Kotlin test class
// (qa-tests/Qa081ScanTimeoutIntegrationTest.kt) into a clean clone of the commit under test, runs it there
// with Gradle, and checks the result of each scenario. The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa081ScanTimeoutIntegrationTest.kt')
const QA_TARGET = 'app/src/test/kotlin/dexagg/app/qa081/Qa081ScanTimeoutIntegrationTest.kt'
const QA_CLASS = 'dexagg.app.qa081.Qa081ScanTimeoutIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-081-1', 'a scan in the service ends at dexagg.rpc.scan-timeout, not at request-timeout'],
  ['Q-081-2', 'another call in the service ends at dexagg.rpc.request-timeout, not at scan-timeout'],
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

test.beforeAll(() => {
  test.setTimeout(30 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  const run = checkout.gradle(':app:test', '--tests', QA_CLASS, '--continue', '-PskipWeb')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'app', 'build', 'test-results', 'test')
  let files: string[] = []
  try {
    files = readdirSync(dir)
  } catch {
    files = []
  }
  const file = files.find((name) => name.includes('Qa081ScanTimeoutIntegrationTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput)}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 4000) })
  }
})

test.afterAll(() => {
  if (process.env.QA_KEEP_CHECKOUT) console.log(`checkout kept in ${checkout?.dir}`)
  else checkout?.remove()
})

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
