import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-92: the devnet setup tool base (architecture.md 13.7,
// technical-standards.md 14). The tool has no HTTP API, so QA tests it through the command a
// person runs (`npm run setup -- [options]`), its messages, its exit code, and the files it
// writes. This spec copies QA's Vitest test (qa-tests/) into a clean clone of the commit under
// test, runs it there with the clone's own packages, and checks the result of each scenario.
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the test; no
// automated test calls devnet. No product file of the clone is changed; the clone is thrown away.
//
// Q-092-14 (real devnet run: the first run makes the key in ~/.dexagg-devnet/, and a second run
// reports its 0 balance) is a manual check that the task names, so it is not in this spec.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa092DevnetSetup.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa092DevnetSetup.test.ts'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-092-1', 'SOLANADEXA-17 AC 5: the first run makes a devnet-only key, prints its public address and the next steps, and stops'],
  ['Q-092-2', 'technical: a key folder inside the repository is refused'],
  ['Q-092-3', 'SOLANADEXA-17 AC 9, first part: too little SOL stops with the message that gives the public address'],
  ['Q-092-4', 'SOLANADEXA-17 AC 9: one lamport below the cost plus the spare stops'],
  ['Q-092-5', 'SOLANADEXA-17 AC 9: at the cost plus the spare the run goes on and lists what is missing'],
  ['Q-092-6', 'technical: the secret key is never printed, on the first run and on a later run'],
  ['Q-092-7', 'technical: a second run while the lock is held stops and names the lock file'],
  ['Q-092-8', 'technical: a lock older than 30 minutes is taken over'],
  ['Q-092-9', 'technical, 13.7.2: a lock renewed 4 minutes ago is held'],
  ['Q-092-10', 'technical: a crash in the new-file write keeps the old result file whole'],
  ['Q-092-11', 'technical: a crash at the rename keeps the old result file whole'],
  ['Q-092-12', 'technical, 13.7.1: a wrong option or value stops before any chain call and names the option'],
  ['Q-092-13', 'technical, 13.7.1: a set that does not exist stops before any chain call'],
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
    ['test', '--', 'qa-tests/Qa092DevnetSetup.test.ts', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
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
