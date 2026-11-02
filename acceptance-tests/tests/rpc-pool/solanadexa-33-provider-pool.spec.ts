import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-33: the RPC provider pool with failover and recovery (architecture.md 4.2,
// SOLANADEXA-10 AC 1 to AC 8 at RPC level, and the technical criteria of the task). The pool has no HTTP API yet,
// so QA drives it through its public Kotlin API and through the whole Spring Boot service:
// * qa-tests/Qa033ProviderPoolIntegrationTest.kt runs in `solana-rpc` against fake RPC servers;
// * qa-tests/Qa033RpcWiringIntegrationTest.kt starts the service (DexAggApplication) with Testcontainers PostgreSQL
//   and fake RPC servers as providers.
// This spec copies both files into a clean clone of the commit under test, runs them there with Gradle, and checks
// the result of each scenario. The product files of the clone are not changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  className: string
  module: string
}

const CLASSES: QaClass[] = [
  {
    source: 'Qa033ProviderPoolIntegrationTest.kt',
    target: 'solana-rpc/src/test/kotlin/dexagg/solana/rpc/qa033/Qa033ProviderPoolIntegrationTest.kt',
    className: 'dexagg.solana.rpc.qa033.Qa033ProviderPoolIntegrationTest',
    module: 'solana-rpc',
  },
  {
    source: 'Qa033RpcWiringIntegrationTest.kt',
    target: 'app/src/test/kotlin/dexagg/app/qa033/Qa033RpcWiringIntegrationTest.kt',
    className: 'dexagg.app.qa033.Qa033RpcWiringIntegrationTest',
    module: 'app',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-033-1', 'AC 2 all free up: paid gets zero over many calls and probe intervals'],
  ['Q-033-2', 'rule 3 round robin, the turn moves once per call'],
  ['Q-033-3', 'AC 3 one free provider DOWN'],
  ['Q-033-4', 'AC 3 one free provider HANG'],
  ['Q-033-5', 'AC 4 all free DOWN: paid answers'],
  ['Q-033-6', 'AC 5 failed free provider UP again: used, paid gets no new requests'],
  ['Q-033-7', 'AC 5 one free provider back: gets its turn again'],
  ['Q-033-8', 'AC 6 all DOWN: NoProviderAvailable, probes go on, one free UP: calls work'],
  ['Q-033-9', 'AC 6 all DOWN, then paid UP: calls work'],
  ['Q-033-10', 'AC 7 F1 refuses getProgramAccounts'],
  ['Q-033-11', 'AC 7 F1 refuses getMultipleAccounts above 10 accounts'],
  ['Q-033-12', 'AC 8 both free refuse getProgramAccounts, other calls at the same time'],
  ['Q-033-13', 'all providers refuse: NoProviderAvailable with each refusal'],
  ['Q-033-14', '-32005 in HTTP 200 marks down'],
  ['Q-033-15', '429 in HTTP 200 marks down'],
  ['Q-033-16', '-32603 marks down'],
  ['Q-033-17', 'fake mode RPC_ERROR marks down'],
  ['Q-033-18', 'each provider at most once per call'],
  ['Q-033-19', '4.2 example 4: F1 DOWN, F2 refuses, then P'],
  ['Q-033-20', '16 threads while a provider goes down and another refuses'],
  ['Q-033-21', 'rule 7 only down providers are probed, with getSlot'],
  ['Q-033-22', 'rule 3 max-accounts skip'],
  ['Q-033-23', 'AC 1 two provider lists in the settings, each used'],
  ['Q-033-24', 'probe runs with the service and stops at shutdown'],
  ['Q-033-25', 'no log line holds a URL; WARN, INFO, DEBUG by name'],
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
  test.setTimeout(30 * 60 * 1000)
  checkout = new CleanCheckout()
  const args: string[] = []
  for (const qa of CLASSES) {
    checkout.writeFile(qa.target, readFileSync(join(__dirname, 'qa-tests', qa.source), 'utf8'))
    args.push(`:${qa.module}:test`, '--tests', qa.className)
  }
  const run = checkout.gradle(...args, '--continue', '-PskipWeb')
  gradleOutput = run.output
  for (const qa of CLASSES) {
    const dir = join(checkout.dir, qa.module, 'build', 'test-results', 'test')
    let files: string[] = []
    try {
      files = readdirSync(dir)
    } catch {
      files = []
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

test.afterAll(() => {
  if (process.env.QA_KEEP_CHECKOUT) console.log(`checkout kept in ${checkout?.dir}`)
  else checkout?.remove()
})

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
