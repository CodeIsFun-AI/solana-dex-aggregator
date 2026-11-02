import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-49: the Raydium CLMM adapter in solana-dex (architecture.md 6.4, 6.5, 6.6). This is a library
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
    source: 'Qa049RaydiumClmmTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/raydium/clmm/qa049/Qa049RaydiumClmmTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.raydium.clmm.qa049.Qa049RaydiumClmmTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-049-1', 'F-11 AC 1 real pools decode with mints, vaults, config, decimals and tick spacing'],
  ['Q-049-2', 'F-11 AC 1 pool state numbers are plausible for a live pool'],
  ['Q-049-3', 'F-11 AC 1 AmmConfig decodes to its tick spacing and valid fee rates'],
  ['Q-049-4', 'F-11 AC 1 tick arrays decode to their pool, start index and 60 ticks'],
  ['Q-049-5', 'F-11 AC 1 bitmap extension decodes to its pool with 14 groups each side'],
  ['Q-049-6', 'tech liveAccounts of the fixture pools gives exactly the expected addresses'],
  ['Q-049-7', 'tech next tick arrays count N is a constructor value'],
  ['Q-049-8', 'tech the overload with the saved bitmap extension gives the same list inside the pool bitmap'],
  ['Q-049-9', 'tech tick array address from findProgramAddress matches every real account'],
  ['Q-049-10', 'tech cut, wrong-owner, wrong-tag and empty data give null and never throw'],
  ['Q-049-11', 'tech decodePool and liveAccounts never crash on broken pool accounts'],
  ['Q-049-12', '6-4 decodeKeys on the discovery slice gives the same keys as decodePool'],
  ['Q-049-13', '6-4 adapter name and program address'],
  ['Q-049-14', '6-6 at least two real pools are saved and every fixture names its source and slot'],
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
