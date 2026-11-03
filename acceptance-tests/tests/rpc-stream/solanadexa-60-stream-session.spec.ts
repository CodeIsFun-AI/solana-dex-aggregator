import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-60: the pool change stream session of one provider (architecture.md 4.5, 4.6,
// ADR-010, SOLANADEXA-11 AC 8 stream part). The session has no HTTP API, so QA drives it through its public Kotlin
// API: this spec copies QA's Kotlin test class into a clean clone of the commit under test, runs it there with
// Gradle against the fake stream server, and checks the result of each scenario.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa060StreamSessionIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa060/Qa060StreamSessionIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa060.Qa060StreamSessionIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-060-1', 'AC 8 stream part: live while slots come, not live when silent longer than the limit'],
  ['Q-060-2', 'a put account reaches the listener as AccountChanged with slot and data'],
  ['Q-060-3', 'CLOSED on the fake server gives Closed once'],
  ['Q-060-4', 'a connection refused at the handshake gives Closed once'],
  ['Q-060-5', 'a stopped server gives Closed once'],
  ['Q-060-6', 'one subscription per program and one slot subscription, each confirmed'],
  ['Q-060-7', 'liveSince is null before live and the time it became live'],
  ['Q-060-8', 'a session that stopped being live does not become live again'],
  ['Q-060-9', 'close ends the session with one Closed'],
  ['Q-060-10', 'not live while a subscription is not confirmed'],
  ['Q-060-11', 'filters are sent; other accounts are not delivered'],
  ['Q-060-12', 'event order and received times from the clock'],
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
  test.setTimeout(20 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  const run = checkout.gradle(':solana-rpc:test', '--tests', QA_CLASS, '--continue')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'solana-rpc', 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes('Qa060StreamSessionIntegrationTest'))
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

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
