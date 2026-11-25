import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-93: the devnet setup tool's token step
// (architecture.md 13.7.4, 13.7.5, 6.2; technical-standards.md 14). The tool has
// no HTTP API, so QA tests it through the command a person runs
// (`npm run setup -- [options]`), the transactions it sends to the chain, its
// messages, its exit code, and the files it writes. This spec copies QA's Vitest
// test (qa-tests/) into a clean clone of the commit under test, runs it there
// with the clone's own packages, and checks the result of each scenario. Every
// chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the test; no
// automated test calls devnet. No product file of the clone is changed; the clone
// is thrown away.
//
// The real devnet checks (the read-back of set 1 and the second real run) are
// manual checks that the QA report names; they are not in this spec.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa093DevnetTokens.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa093DevnetTokens.test.ts'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-093-1', 'SOLANADEXA-17 AC 6: a run makes the six test tokens with 6 decimals, the key as authority, and the full supply'],
  ['Q-093-2', 'SOLANADEXA-17 AC 11: each metadata account is at the Metaplex address of its mint and decodes by the 6.2 rule to its symbol'],
  ['Q-093-3', 'SOLANADEXA-17 AC 11 / PD-13: a metadata account that reads back a wrong symbol stops the run before more tokens are made'],
  ['Q-093-4', 'SOLANADEXA-17 AC 7: a second run makes nothing new and changes no token'],
  ['Q-093-5', 'SOLANADEXA-17 AC 9: a stop for too little SOL keeps the tokens made, and a later run makes only the rest'],
  ['Q-093-6', 'SOLANADEXA-17 AC 9: a stop between a mint and its metadata keeps the mint, and the next run reuses it'],
  ['Q-093-7', 'technical: the supply step mints exactly the missing base units, with no rounding'],
]

interface CaseResult {
  status: string
  detail: string
}

interface VitestJson {
  testResults?: Array<{
    assertionResults?: Array<{ title?: string; fullName?: string; status?: string; failureMessages?: string[] }>
  }>
}

let checkout: CleanCheckout | undefined
let output = ''
const results = new Map<string, CaseResult>()

test.beforeAll(() => {
  test.setTimeout(20 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(join(__dirname, 'qa-tests', QA_FILE), 'utf8'))

  const project = join(checkout.dir, 'devnet-setup')
  const install = run('npm', ['ci'], project)
  output += `npm ci:\n${install.output}\n`
  if (install.code !== 0) return

  const testRun = run(
    'npm',
    ['test', '--', 'qa-tests/Qa093DevnetTokens.test.ts', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
    project,
  )
  output += `npm test:\n${testRun.output}\n`
  const reportPath = join(project, RESULTS_FILE)
  if (!existsSync(reportPath)) return

  let report: VitestJson
  try {
    report = JSON.parse(readFileSync(reportPath, 'utf8')) as VitestJson
  } catch {
    output += `could not read ${RESULTS_FILE}\n`
    return
  }
  for (const file of report.testResults ?? []) {
    for (const assertion of file.assertionResults ?? []) {
      const title = assertion.fullName ?? assertion.title ?? ''
      const id = title.split(' ')[0]
      results.set(id, {
        status: assertion.status ?? 'unknown',
        detail: (assertion.failureMessages ?? []).join('\n').slice(0, 4000),
      })
    }
  }
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; output:\n${tail(output)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}