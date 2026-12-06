import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-121: the devnet setup lock (architecture.md
// 13.7.2, 13.7.3, 13.7.6; technical-standards.md 14). The tool has no HTTP API,
// so QA tests it through the command a person runs (`npm run setup -- [options]`),
// its messages, its exit code, the transactions it sends, and the files it
// writes. This spec copies QA's Vitest test (qa-tests/) into a clean clone of
// the commit under test, runs it there with the clone's own packages, and checks
// the result of each scenario. Every chain answer comes from a fake JSON-RPC
// server on 127.0.0.1 inside the test; no automated test calls devnet. No
// product file of the clone is changed; the clone is thrown away.
//
// Q-121-4, Q-121-6, Q-121-10, and Q-121-11 use fake timers with the lock
// module's injected clock, because the 5-minute rule and "the renewal stops at
// the end" cannot be seen from a real clock without waiting minutes.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa121DevnetLock.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa121DevnetLock.test.ts'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-121-1', "technical, R1-1: a run that lost its lock leaves the other run's lock byte for byte, and the next run is held"],
  ['Q-121-2', 'technical, 13.7.2: a run whose lock is taken over stops before its next transaction and saves nothing more'],
  ['Q-121-3', 'technical, 13.7.2: a run whose lock file is deleted stops before its next transaction and makes no lock file again'],
  ['Q-121-4', 'technical, 13.7.2: a working run renews its lock, so a second run more than 5 minutes after the start is held'],
  ['Q-121-5', 'technical, 13.7.2: a lock within 5 minutes is held, and a lock further away or in 2099 is taken over'],
  ['Q-121-6', 'technical, 13.7.2: a lock time exactly 5 minutes before or after now is held, and one millisecond more is taken over'],
  ['Q-121-7', 'technical, 13.7.2: a lock with no readable time is held or taken over by the file time'],
  ['Q-121-8', 'technical, 13.7.2: a lock of the older form with only startedAt follows the 5-minute rule'],
  ['Q-121-9', 'technical, 13.7.2: the run frees its own lock with exit code 0 and with exit code 1'],
  ['Q-121-10', 'technical, 13.7.2: the renewal stops at the end of the run'],
  ['Q-121-11', 'technical, 13.7.2: a renewal that cannot write the file makes the next check report a lost lock'],
  ['Q-121-12', 'technical, 13.7.2: a run whose lock is taken over before a save stops before that save'],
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
    ['test', '--', 'qa-tests/Qa121DevnetLock.test.ts', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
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
