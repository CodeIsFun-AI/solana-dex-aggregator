import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-37: Solana keys, base58, program addresses (PDAs), and SolanaChainRules
// (architecture.md 5.1, 6.1). This is a library with no HTTP API, so QA drives it through its public Kotlin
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
    source: 'Qa037SolanaKeysTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/keys/qa037/Qa037SolanaKeysTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.keys.qa037.Qa037SolanaKeysTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-037-1', 'SOLANADEXA-12 AC 3 and AC 4: mint looks like an address, symbol does not'],
  ['Q-037-2', '32-byte texts look like an address, also with leading 1 signs'],
  ['Q-037-3', '31-byte and 33-byte texts do not look like an address'],
  ['Q-037-4', 'text with 0, O, I, or l does not look like an address'],
  ['Q-037-5', 'empty and blank text do not look like an address'],
  ['Q-037-6', 'SOLANADEXA-13 AC 6: chain solana, max amount 2^64 - 1'],
  ['Q-037-7', 'base58 round trip of known keys'],
  ['Q-037-8', 'base58 round trip with leading zero bytes'],
  ['Q-037-9', 'base58 decode refuses signs outside the alphabet'],
  ['Q-037-10', 'pubkeys are equal by bytes'],
  ['Q-037-11', 'bad text gives a clear error'],
  ['Q-037-12', 'bytes that are not 32 long give a clear error'],
  ['Q-037-13', 'program address constants match the 6.1 table'],
  ['Q-037-14', 'USDC Metaplex metadata address and bump'],
  ['Q-037-15', 'wrapped SOL Metaplex metadata address'],
  ['Q-037-16', 'associated token account of the Raydium AMM authority'],
  ['Q-037-17', 'helloWorld PDA takes bump 254'],
  ['Q-037-18', 'PDA that takes bump 253'],
  ['Q-037-19', 'same seeds give the same address'],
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
