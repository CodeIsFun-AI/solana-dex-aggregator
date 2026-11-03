import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-53: the Meteora DLMM decode and live accounts in solana-dex (architecture.md 6.4, 6.5, 12). This is a library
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
    source: 'Qa053MeteoraDlmmDecodeTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/meteora/dlmm/qa053/Qa053MeteoraDlmmDecodeTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.meteora.dlmm.qa053.Qa053MeteoraDlmmDecodeTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-053-1', 'F-11 AC 1 a real pair decodes to the values in its raw bytes'],
  ['Q-053-2', 'F-11 AC 1 the second real pair and the pair with a pair type decode to the values in their raw bytes'],
  ['Q-053-3', 'F-11 AC 1 a real BinArrayBitmapExtension decodes to the bits in its raw bytes'],
  ['Q-053-4', 'F-11 AC 1 every real bin array fixture decodes to the amounts and prices in its raw bytes'],
  ['Q-053-5', 'SOLANADEXA-53 tech bin array and extension addresses equal the addresses on chain'],
  ['Q-053-6', 'SOLANADEXA-53 tech liveAccounts without an extension in lastAccounts gives exactly the expected addresses'],
  ['Q-053-7', 'SOLANADEXA-53 tech liveAccounts with the extension in lastAccounts gives exactly the expected addresses'],
  ['Q-053-8', 'SOLANADEXA-53 tech an extension of another pair, wrong owner, cut, or at another key is not used'],
  ['Q-053-9', 'SOLANADEXA-53 tech N is a constructor value with default 3 and changes the number of arrays'],
  ['Q-053-10', 'F-11 AC 1 decodePool gives the static data of a real pair'],
  ['Q-053-11', 'SOLANADEXA-53 tech wrong owner, cut, longer, wrong tag, and other account types give null from every decoder'],
  ['Q-053-12', 'SOLANADEXA-53 tech liveAccounts, decodeKeys, spotPrice and buildPool never throw on broken pool data'],
  ['Q-053-13', 'SOLANADEXA-53 tech decodeKeys on the discovery slice gives the keys of decodePool, a short slice gives null'],
  ['Q-053-14', 'SOLANADEXA-53 tech the fixtures hold three real pairs with live accounts, source and slot'],
  ['Q-053-15', 'SOLANADEXA-53 tech edges of the pair bitmap and of the extension are named exactly'],
  ['Q-053-16', 'SOLANADEXA-53 tech extreme active ids and extension bits never crash'],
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
