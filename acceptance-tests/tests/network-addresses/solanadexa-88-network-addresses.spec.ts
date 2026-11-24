import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-88: the per-network address table in solana-dex (architecture.md 13.2).
// The table, the adapters, and the balance reader are libraries with no HTTP API, so QA drives them through
// their public Kotlin API: this spec copies QA's Kotlin test classes (qa-tests/) into a clean clone of the commit
// under test, runs them there with Gradle, and checks each scenario. No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa088NetworkAddressesTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/qa088/Qa088NetworkAddressesTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.qa088.Qa088NetworkAddressesTest',
  },
  {
    source: 'Qa088BalanceReaderNetworkTest.kt',
    target: 'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa088/Qa088BalanceReaderNetworkTest.kt',
    module: 'solana-indexer',
    className: 'dexagg.solana.indexer.qa088.Qa088BalanceReaderNetworkTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-088-1', 'F-17 AC 1 the mainnet table holds the 6_5 programs and the 7_5 vault authorities'],
  ['Q-088-2', 'F-17 AC 1 each mainnet adapter still accepts its pool and keeps the 6_7 discovery filter'],
  ['Q-088-3', 'F-17 AC 10 the devnet Raydium AMM v4 adapter accepts the devnet owner and refuses the mainnet owner'],
  ['Q-088-4', 'F-17 AC 10 the devnet Raydium CPMM adapter accepts the devnet owner and refuses the mainnet owner'],
  ['Q-088-5', 'F-17 AC 10 the devnet Raydium CLMM adapter accepts the devnet owner and refuses the mainnet owner'],
  ['Q-088-6', 'F-17 AC 10 the Orca adapter of both networks accepts an account of the one Orca program'],
  ['Q-088-7', 'F-17 AC 10 the DLMM adapter of both networks accepts an account of the one DLMM program'],
  ['Q-088-8', 'technical each vault authority of both networks is the PDA of its program'],
  ['Q-088-9', 'technical the devnet CLMM adapter names the SDK tick array and bitmap extension'],
  ['Q-088-10', 'technical the devnet Whirlpools tick array matches the SDK'],
  ['Q-088-11', 'technical the devnet DLMM bin array matches the SDK'],
  ['Q-088-12', 'technical no mainnet program address is written outside the table'],
  ['Q-088-13', 'technical DexAdapters gives the five FR-1 adapters of each network'],
  ['Q-088-14', '13_2 the balance reader of mainnet scans the mainnet vault authorities'],
  ['Q-088-15', '13_2 the balance reader of devnet scans the devnet vault authorities'],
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