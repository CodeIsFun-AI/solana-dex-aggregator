import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-34: the provider statistics endpoint GET /api/v1/rpc-providers/stats
// (architecture.md 8.4, 4.3, 8.1; SOLANADEXA-16 AC 1, 3, 4, 6, 7). The `acceptance` profile does not exist yet, and
// no HTTP endpoint makes RPC calls yet, so QA starts the whole service (DexAggApplication) with Testcontainers
// PostgreSQL and fake RPC servers as providers, makes calls through the `SolanaRpc` bean, and reads the endpoint over
// real HTTP: qa-tests/Qa034ProviderStatsApiIntegrationTest.kt. This spec copies that file into a clean clone of the
// commit under test, runs it there with Gradle, and checks the result of each scenario. The product files of the
// clone are not changed.

test.describe.configure({ mode: 'serial' })

const SOURCE = 'Qa034ProviderStatsApiIntegrationTest.kt'
const TARGET = 'app/src/test/kotlin/dexagg/app/qa034/Qa034ProviderStatsApiIntegrationTest.kt'
const CLASS_NAME = 'dexagg.app.qa034.Qa034ProviderStatsApiIntegrationTest'

const SCENARIOS: Array<[string, string]> = [
  ['Q-034-1', 'AC 1 every set provider with every field, exact names and order, settings order'],
  ['Q-034-2', 'AC 7 right after the start: zeros and dataDelaySeconds null'],
  ['Q-034-3', '8.4 startedAt is ISO-8601 UTC text of the service start'],
  ['Q-034-4', 'AC 1 requests count every call, percentiles whole numbers in order'],
  ['Q-034-5', 'AC 7 unused paid provider shows zeros and null while free ones have data'],
  ['Q-034-6', 'AC 3 DOWN provider: errors and requests go up, still in the answer'],
  ['Q-034-7', 'AC 3 HANG provider: errors go up, slow call in the percentiles'],
  ['Q-034-8', 'AC 3 RPC_ERROR providers and failing paid backup: errors go up'],
  ['Q-034-9', '4.3 data delay values, newest 0, null until first data'],
  ['Q-034-10', 'AC 4 after a new start all numbers are zero'],
  ['Q-034-11', 'AC 6 no credit field'],
  ['Q-034-12', 'no provider URL, host, port, or URL key in the body'],
  ['Q-034-13', '8.1 other HTTP method gives 405 METHOD_NOT_ALLOWED'],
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
  checkout.writeFile(TARGET, readFileSync(join(__dirname, 'qa-tests', SOURCE), 'utf8'))
  const run = checkout.gradle(':app:test', '--tests', CLASS_NAME, '-PskipWeb')
  gradleOutput = run.output
  const dir = join(checkout.dir, 'app', 'build', 'test-results', 'test')
  let files: string[] = []
  try {
    files = readdirSync(dir)
  } catch {
    files = []
  }
  const file = files.find((name) => name.includes(CLASS_NAME))
  if (!file) return
  const reportXml = readFileSync(join(dir, file), 'utf8')
  for (const match of reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(id, { status, detail: decode(body).slice(0, 4000) })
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
