import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-61: the stream pool with failover to the paid stream (architecture.md 4.7,
// PD-21, SOLANADEXA-11 AC 10 stream part). The pool has no HTTP API for this, so QA drives it through its public
// Kotlin API: this spec copies QA's Kotlin test class into a clean clone of the commit under test, runs it there with
// Gradle against the fake stream servers, and checks the result of each scenario. The whole build runs in the same
// clone afterwards, with QA's class in it.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa061StreamPoolFailoverIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa061/Qa061StreamPoolFailoverIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa061.Qa061StreamPoolFailoverIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-061-1', 'F-11 AC 10 the free streams live and the paid stream only while no free stream is live'],
  ['Q-061-2', 'PD-21 never more than two free sessions and F3 takes the place of a lost F1'],
  ['Q-061-3', 'a change sent by both sessions reaches the listener once and an older slot is dropped'],
  ['Q-061-4', 'a silent session is lost after the silence limit and the next free provider takes its place'],
  ['Q-061-5', 'a subscription answered with an error is never live and is lost by silence'],
  ['Q-061-6', 'a paid session closed by rule 3 is not a loss and opens again at once'],
  ['Q-061-7', 'a session lost by silence is lost once also after its Closed arrives'],
  ['Q-061-8', 'close closes every session and opens no session again'],
  ['Q-061-9', 'the INFO lines of rule 7 name the provider and never the ws-url'],
  ['Q-061-12', 'the pool opens no session before it is started'],
  ['Q-061-13', 'status gives name, kind, liveSince and the last slot time of a live session'],
  ['Q-061-14', 'only providers with a ws-url take part in settings order'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

function decode(text: string): string {
  return text
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&#(\d+);/g, (_, code) => String.fromCharCode(Number(code)))
    .replace(/&amp;/g, '&')
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
const results = new Map<string, CaseResult>()
let buildCode = -1
let buildOutput = ''

test.beforeAll(() => {
  test.setTimeout(40 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(QA_SOURCE, 'utf8'))
  const run = checkout.gradle(':solana-rpc:test', '--tests', QA_CLASS, '--continue')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'solana-rpc', 'build', 'test-results', 'test')
  const file = readdirSync(dir).find((name) => name.includes('Qa061StreamPoolFailoverIntegrationTest'))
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

  // The whole backend build, with QA's class in it and every existing test.
  const build = checkout.gradle('build')
  buildCode = build.code
  buildOutput = build.output
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-061-15 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
