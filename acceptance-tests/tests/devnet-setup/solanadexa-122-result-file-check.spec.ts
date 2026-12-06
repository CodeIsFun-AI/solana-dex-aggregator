import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-122: the checked read of the devnet setup
// tool's result file (architecture.md 13.7.5 "Reading the file", 13.7.6;
// technical-standards.md 14). The tool has no HTTP API, so QA tests it through
// the command a person runs (`npm run setup -- [options]`), its messages, its
// exit code, the transactions it sends to the chain, and the files it writes.
// This spec copies QA's Vitest test (qa-tests/) into a clean clone of the commit
// under test, runs it there with the clone's own packages, and checks the result
// of each scenario. Every chain answer comes from a fake JSON-RPC server on
// 127.0.0.1 inside the test; no automated test calls devnet. No product file of
// the clone is changed; the clone is thrown away.
//
// The real devnet check (a plain run on the shared key folder, with the same
// SHA-256 of sets.json before and after) is a manual check that the QA report
// names; it is not in this spec.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa122SetsFileCheck.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa122SetsFileCheck.test.ts'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-122-1', 'R1-2 probe: a pool record with no accounts list is refused'],
  ['Q-122-2', 'R1-2 probe: the token record { "symbol": "X" } is refused'],
  ['Q-122-3', 'R1-2 probe: the pool DEX "Raydium AMM v5" is refused'],
  ['Q-122-4', 'each row of the 13.7.5 table with one wrong value is refused, naming set, record, and field'],
  ['Q-122-5', 'an unknown field and a missing field are both refused'],
  ['Q-122-6', 'two sets with the same number are refused'],
  ['Q-122-7', 'two token records with the same symbol in a set are refused'],
  ['Q-122-8', 'two pool records with the same number in a set are refused'],
  ['Q-122-9', 'two accounts with the same name in a pool are refused'],
  ['Q-122-10', 'an anchor whose mint is not the TST3 token, or an anchor with no TST3 record, is refused'],
  ['Q-122-11', 'a pool whose token has no token record is refused'],
  ['Q-122-12', '--new-set saves no set and makes no chain call on an invalid file'],
  ['Q-122-13', 'a broken record in another set stops a plain run on set 1'],
  ['Q-122-14', 'file-form problems never end in the "Set broken" message'],
  ['Q-122-15', 'a file that is not JSON stops with "Result file not valid" and names JSON'],
  ['Q-122-16', 'files the tool writes and the documented shapes pass the check'],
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
    ['test', '--', 'qa-tests/Qa122SetsFileCheck.test.ts', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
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
