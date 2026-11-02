import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-51: the Orca Whirlpools decode and live accounts in solana-dex (architecture.md 6.4, 6.5, 12). This is a library
// with no HTTP API, so QA drives it through its public Kotlin API: this spec copies QA's Kotlin test class
// (qa-tests/) into a clean clone of the commit under test, runs it there with Gradle, and checks each scenario.
// No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa051OrcaWhirlpoolsDecodeTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/orca/whirlpools/qa051/Qa051OrcaWhirlpoolsDecodeTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.orca.whirlpools.qa051.Qa051OrcaWhirlpoolsDecodeTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-051-1', 'F-11 AC 1 a real normal pool decodes to the values in its raw bytes'],
  ['Q-051-2', 'F-11 AC 1 a real adaptive fee pool decodes and is marked adaptive'],
  ['Q-051-3', 'F-11 AC 1 every real tick array of both formats decodes to the values in its raw bytes'],
  ['Q-051-4', 'F-11 AC 1 the real oracle decodes to the values in its raw bytes'],
  ['Q-051-5', 'tech liveAccounts of the normal pool names exactly the expected addresses'],
  ['Q-051-6', 'tech liveAccounts of the adaptive pool names the arrays and the oracle'],
  ['Q-051-7', 'tech N is a constructor value with default 3 and changes the number of arrays'],
  ['Q-051-8', 'tech wrong owner data gives null from every decoder and from decodePool'],
  ['Q-051-9', 'tech cut, longer, or wrong-tag data gives null and never a crash'],
  ['Q-051-10', 'tech a cut dynamic tick array at every length gives null or a result, never a crash'],
  ['Q-051-11', 'tech liveAccounts, decodeKeys, spotPrice and buildPool never throw on broken pool data'],
  ['Q-051-12', 'tech decodeKeys on the discovery slice gives the keys of decodePool, a short slice gives null'],
  ['Q-051-13', 'tech the fixtures hold two real pools, one adaptive, each with live accounts, source and slot'],
  ['Q-051-14', 'tech a pool at the edge of the tick range names only arrays of the program and never crashes'],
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
