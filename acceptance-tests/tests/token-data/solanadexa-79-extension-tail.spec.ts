import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-79: the end of the Token-2022 extension list (architecture.md 6.2,
// SOLANADEXA-13 AC 8 fee side). This is a library with no HTTP API, so QA drives it through its public Kotlin API:
// this spec copies QA's Kotlin test class (qa-tests/) into a clean clone of the commit under test, runs it there with
// Gradle, and checks each scenario. No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  module: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa079ExtensionTailTest.kt',
    target: 'solana-dex/src/test/kotlin/dexagg/solana/dex/token/qa079/Qa079ExtensionTailTest.kt',
    module: 'solana-dex',
    className: 'dexagg.solana.dex.token.qa079.Qa079ExtensionTailTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-079-1', 'AC 13-8 a cut TransferFeeConfig header gives a decode error, never no fee'],
  ['Q-079-2', '167 bytes with one tail byte of any value decode with no fee and no symbol'],
  ['Q-079-3', '168 and 169 bytes with tail type 0 decode with no fee and no symbol'],
  ['Q-079-4', '168 and 169 bytes with a tail type other than 0 give a decode error'],
  ['Q-079-5', 'a valid list followed by type 0 padding decodes the entries before it'],
  ['Q-079-6', 'a valid list followed by 1 byte decodes, by 2 or 3 bytes from a non-zero type errors'],
  ['Q-079-7', 'sizes 82 and 166 decode, sizes 83 to 165 give a decode error'],
  ['Q-079-8', 'an extension length longer than the bytes left gives a decode error'],
  ['Q-079-9', 'every cut and every stray tail gives MintData or a decode error, never a crash'],
  ['Q-079-10', 'a list that ends exactly at the end of the data decodes all its entries'],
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
