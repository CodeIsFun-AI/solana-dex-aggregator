import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-45: Solana token data decoders in solana-dex (architecture.md 6.2). This is a library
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
    source: 'Qa045TokenDataTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/token/qa045/Qa045TokenDataTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.token.qa045.Qa045TokenDataTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-045-1', 'AC 12-6 USDC mint gives 6 decimals, no fee, no Token-2022 symbol'],
  ['Q-045-2', 'AC 12-6 USDC Metaplex metadata gives the symbol USDC'],
  ['Q-045-3', 'AC 12-6 PYUSD mint gives decimals, fee config and symbol'],
  ['Q-045-4', 'AC 12-7 mint with no metadata gets an empty symbol'],
  ['Q-045-5', 'Technical: Metaplex metadata address'],
  ['Q-045-6', 'AC 13-8 fee with 0 basis points'],
  ['Q-045-7', 'AC 13-8 fee rounds up'],
  ['Q-045-8', 'AC 13-8 fee is capped'],
  ['Q-045-9', 'AC 13-8 older and newer fee by epoch, epoch exactly at the newer one'],
  ['Q-045-10', 'AC 13-8 Token-2022 mint with a fee decodes and follows the epoch'],
  ['Q-045-11', 'Unknown extensions are skipped, TokenMetadata is read'],
  ['Q-045-12', 'AC 12-6/7 symbol rule'],
  ['Q-045-13', 'AC 12-6 TokenMetadata symbol with NUL padding'],
  ['Q-045-14', 'Technical: mint with a wrong owner gives a decode error'],
  ['Q-045-15', 'Technical: metadata with a wrong owner or other mint gives a decode error'],
  ['Q-045-16', 'Technical: cut mint data gives a decode error, never a crash'],
  ['Q-045-17', 'Technical: cut Metaplex data gives a decode error, never a crash'],
  ['Q-045-18', 'Technical: wrong size mint gives a decode error'],
  ['Q-045-19', 'Technical: extension longer than the data gives a decode error'],
  ['Q-045-20', 'Technical: symbol length longer than the data gives a decode error'],
  ['Q-045-21', 'Technical: symbol that is not UTF-8 gives a decode error'],
  ['Q-045-22', 'Decode error message has no stack trace'],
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
