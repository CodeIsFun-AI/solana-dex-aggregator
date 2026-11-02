import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-38: token search in the core
// (architecture.md 5.5). This is a core library with no HTTP API, so QA drives it through its public Kotlin
// API: this spec copies QA's Kotlin test class (qa-tests/) into a clean clone of the commit under test, runs it
// there with Gradle, and checks the result of each scenario. No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa038TokenSearchTest.kt',
    target: 'core/src/test/kotlin/dexagg/core/search/qa038/Qa038TokenSearchTest.kt',
    module: 'core',
    className: 'dexagg.core.search.qa038.Qa038TokenSearchTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-038-1', 'AC 1: shared symbol returns every token, sorted by address'],
  ['Q-038-2', 'AC 2: token with no indexed pool is never returned'],
  ['Q-038-3', 'AC 3: address of a snapshot token returns exactly that token'],
  ['Q-038-4', 'AC 3: odd-looking address is still found exactly'],
  ['Q-038-5', 'AC 4: unknown address-like query gives token not found'],
  ['Q-038-6', 'AC 4: address in other case gives token not found'],
  ['Q-038-7', 'AC 4: address-like query equal to a symbol gives token not found'],
  ['Q-038-8', 'AC 6: symbol search ignores case'],
  ['Q-038-9', 'AC 6: symbol search needs the whole symbol'],
  ['Q-038-10', 'AC 6: Locale ROOT on a Turkish default locale'],
  ['Q-038-11', 'AC 7: empty-symbol token is found by address'],
  ['Q-038-12', 'AC 7: empty-symbol token is never found by a symbol query'],
  ['Q-038-13', 'technical: 65 characters gives an empty symbol result'],
  ['Q-038-14', 'technical: 64 characters is searched'],
  ['Q-038-15', 'technical: spaces at the ends are trimmed'],
  ['Q-038-16', 'no symbol match gives an empty symbol result'],
  ['Q-038-17', 'first start: empty snapshot finds nothing'],
  ['Q-038-18', 'ChainRules come from the constructor'],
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
  const args: string[] = []
  for (const qa of QA_CLASSES) {
    checkout.writeFile(qa.target, readFileSync(join(__dirname, 'qa-tests', qa.source), 'utf8'))
    args.push(`:${qa.module}:test`, '--tests', qa.className)
  }
  const run = checkout.gradle(...args, '--continue')
  gradleOutput = run.output
  for (const qa of QA_CLASSES) {
    const dir = join(checkout.dir, qa.module, 'build', 'test-results', 'test')
    let files: string[] = []
    try {
      files = readdirSync(dir)
    } catch {
      continue
    }
    const file = files.find((name) => name.includes(qa.className))
    if (!file) continue
    const reportXml = readFileSync(join(dir, file), 'utf8')
    const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
    for (const match of cases) {
      const name = decode(match[1])
      const body = match[3] ?? ''
      const id = name.split(' ')[0]
      const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
      results.set(id, { status, detail: decode(body).slice(0, 4000) })
    }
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
