import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-83: log line checks in the tests of `solana-rpc` (architecture.md 2.2 and
// 4.5, technical-standards.md 6 and 8, ADR-018). The helper and the session have no HTTP API, so QA drives them
// through the module's public Kotlin API: this spec copies QA's Kotlin test class into a clean clone of the commit
// under test, runs it there with Gradle against the fake stream server, and checks the result of each scenario.
// The classpath, the logback-test.xml, the test heap, and the whole build are checked in the same clone.

test.describe.configure({ mode: 'serial' })

const QA_SOURCE = join(__dirname, 'qa-tests', 'Qa083LogLinesIntegrationTest.kt')
const QA_TARGET = 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa083/Qa083LogLinesIntegrationTest.kt'
const QA_CLASS = 'dexagg.solana.rpc.qa083.Qa083LogLinesIntegrationTest'

const KOTLIN_SCENARIOS: Array<[string, string]> = [
  ['Q-083-3', 'the helper collects the lines of one class at DEBUG too, with level and text'],
  ['Q-083-4', 'after use the logger has its old level and no extra appender, also on failure'],
  ['Q-083-5', 'the WARN line for an unreadable message names the provider'],
  ['Q-083-6', 'no log line of the session holds the ws-url, its host and port, or a key'],
]

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let gradleOutput = ''
const kotlinResults = new Map<string, CaseResult>()
let runtimeClasspath = ''
let testRuntimeClasspath = ''
let logbackTestXml = ''
let solanaRpcBuild = ''
let buildOutput = ''
let buildCode = -1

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
  const file = readdirSync(dir).find((name) => name.includes('Qa083LogLinesIntegrationTest'))
  if (!file) throw new Error(`no QA test report; Gradle output:\n${tail(gradleOutput)}`)
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    kotlinResults.set(id, { status, detail: decode(body).slice(0, 4000) })
  }

  runtimeClasspath = checkout.gradle(':solana-rpc:dependencies', '--configuration', 'runtimeClasspath').output
  testRuntimeClasspath = checkout.gradle(':solana-rpc:dependencies', '--configuration', 'testRuntimeClasspath').output
  logbackTestXml = checkout.readFile('solana-rpc/src/test/resources/logback-test.xml')
  solanaRpcBuild = checkout.readFile('solana-rpc/build.gradle.kts')

  // The whole build, including every backend test and the web UI build.
  const build = checkout.gradle('build')
  buildCode = build.code
  buildOutput = build.output
})

test.afterAll(() => checkout?.remove())

test('Q-083-1 the runtime classpath has no Logback; only the tests get it', () => {
  const logbackLines = runtimeClasspath.split('\n').filter((line) => /logback/i.test(line))
  expect(logbackLines, `the runtime classpath shows Logback:\n${logbackLines.join('\n')}`).toEqual([])
})

test('Q-083-2 the test runtime classpath has Logback Classic', () => {
  expect(testRuntimeClasspath).toMatch(/logback-classic:[0-9]/)
})

for (const [id, title] of KOTLIN_SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = kotlinResults.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}

test('Q-083-7 logback-test.xml lets the console show only WARN and above', () => {
  expect(logbackTestXml).toContain('ch.qos.logback.classic.filter.ThresholdFilter')
  expect(logbackTestXml).toMatch(/<level>\s*WARN\s*<\/level>/)
})

test('Q-083-8 the test heap of solana-rpc stays 256 MB', () => {
  expect(solanaRpcBuild).toMatch(/maxHeapSize\s*=\s*"256m"/)
})

test('Q-083-9 ./gradlew build passes', () => {
  expect(buildCode, tail(buildOutput, 80)).toBe(0)
  expect(buildOutput).toContain('BUILD SUCCESSFUL')
})
