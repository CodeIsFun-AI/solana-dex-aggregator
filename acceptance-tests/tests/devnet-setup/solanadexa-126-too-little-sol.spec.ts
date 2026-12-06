import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-126: the too-little-SOL stop for refused
// transactions of the devnet setup tool (architecture.md 13.7.3, 13.7.5,
// 13.7.6; technical-standards.md 14). The tool has no HTTP API, so QA tests it
// through the command a person runs (`npm run setup -- [options]`), its
// messages, its exit code, the transactions it sends, and the files it writes.
// This spec copies QA's Vitest test (qa-tests/) into a clean clone of the commit
// under test, runs it there with the clone's own packages, and checks the
// result of each scenario. Every chain answer comes from a fake JSON-RPC server
// on 127.0.0.1 inside the test; no automated test calls devnet. No product file
// of the clone is changed; the clone is thrown away.
//
// Q-126-7 runs `npm run build` and the whole product test suite of the clone
// (`npm test -- test/`), then reports their result.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa126TooLittleSol.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa126TooLittleSol.test.ts'
const QA_RESULTS_FILE = 'qa-results.json'
const SUITE_RESULTS_FILE = 'suite-results.json'

const SCENARIOS: Array<[string, string]> = [
  [
    'Q-126-1',
    'SOLANADEXA-17 AC 9: a createAccount refusal for too little SOL stops with the too-little-SOL message, keeps what was made, and a later run makes only the rest',
  ],
  ['Q-126-2', 'technical: the same refusal with the text only in the error message gives the same stop'],
  ['Q-126-3', 'technical: the message shows the balance read again at the stop, after the SOL the run already spent'],
  ['Q-126-4', 'technical: the SOL needed is the cost of what is still missing, not of the whole set'],
  ['Q-126-5', 'technical: a 0x1 from a program that is not the system program gives the chain call failed message'],
  ['Q-126-6', 'technical: when the second balance read fails, the run still stops for too little SOL'],
  ['Q-126-7', 'technical: npm run build and the product test suite pass'],
]

interface CaseResult {
  status: string
  detail: string
}

interface VitestJson {
  testResults?: Array<{
    assertionResults?: Array<{ title?: string; fullName?: string; status?: string; failureMessages?: string[] }>
    status?: string
    message?: string
  }>
}

let checkout: CleanCheckout | undefined
let output = ''
const results = new Map<string, CaseResult>()

/** Reads a Vitest JSON report into a per-scenario result map. */
function readVitestReport(path: string, into: Map<string, CaseResult>): boolean {
  if (!existsSync(path)) return false
  let report: VitestJson
  try {
    report = JSON.parse(readFileSync(path, 'utf8')) as VitestJson
  } catch {
    output += `could not read ${path}\n`
    return false
  }
  for (const file of report.testResults ?? []) {
    for (const assertion of file.assertionResults ?? []) {
      const title = assertion.fullName ?? assertion.title ?? ''
      const id = title.split(' ')[0]
      into.set(id, {
        status: assertion.status ?? 'unknown',
        detail: (assertion.failureMessages ?? []).join('\n').slice(0, 4000),
      })
    }
  }
  return true
}

test.beforeAll(() => {
  test.setTimeout(30 * 60 * 1000)
  checkout = new CleanCheckout()
  checkout.writeFile(QA_TARGET, readFileSync(join(__dirname, 'qa-tests', QA_FILE), 'utf8'))

  const project = join(checkout.dir, 'devnet-setup')
  const install = run('npm', ['ci'], project)
  output += `npm ci:\n${install.output}\n`
  if (install.code !== 0) {
    results.set('Q-126-7', { status: 'failed', detail: `npm ci failed:\n${tail(output)}` })
    return
  }

  // Q-126-7: the type check and the whole product test suite.
  const build = run('npm', ['run', 'build'], project)
  output += `npm run build:\n${build.output}\n`
  let suiteOk = false
  let suiteDetail = ''
  if (build.code === 0) {
    const suite = run(
      'npm',
      ['test', '--', 'test/', '--reporter=json', `--outputFile=${SUITE_RESULTS_FILE}`],
      project,
    )
    output += `npm test suite:\n${suite.output}\n`
    suiteOk = suite.code === 0
    suiteDetail = suiteOk ? '' : tail(suite.output, 120)
  } else {
    suiteDetail = tail(build.output, 120)
  }
  results.set('Q-126-7', {
    status: build.code === 0 && suiteOk ? 'passed' : 'failed',
    detail: build.code === 0 && suiteOk ? '' : `build or product test suite failed:\n${suiteDetail}`,
  })

  // The QA scenarios, run from this file in the clone.
  const testRun = run(
    'npm',
    ['test', '--', `qa-tests/${QA_FILE}`, '--reporter=json', `--outputFile=${QA_RESULTS_FILE}`],
    project,
  )
  output += `npm test qa-tests:\n${testRun.output}\n`
  readVitestReport(join(project, QA_RESULTS_FILE), results)
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; output:\n${tail(output)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
