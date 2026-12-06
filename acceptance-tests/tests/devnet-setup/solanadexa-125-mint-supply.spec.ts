import { expect, test } from '@playwright/test'
import { existsSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-125: the devnet setup tool decides the
// missing token supply by the mint's supply, not by the amount in the key's
// token account (architecture.md 13.7.5; technical-standards.md 14).
//
// The tool has no HTTP API, so QA tests it through the command a person runs
// (`npm run setup -- [options]`), the transactions it sends to the chain, its
// messages, its exit code, and the files it writes. This spec copies QA's
// Vitest test (qa-tests/) into a clean clone of the commit under test, runs it
// there with the clone's own packages, and checks the result of each scenario.
// Every chain answer comes from a fake JSON-RPC server on 127.0.0.1 inside the
// test; no automated test calls devnet. No product file of the clone is changed;
// the clone is thrown away.
//
// The build and full test suite of devnet-setup/ and the real devnet check are
// checks the QA report names; they are not in this spec.

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa125MintSupply.test.ts'
const QA_TARGET = 'devnet-setup/qa-tests/Qa125MintSupply.test.ts'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-125-1', 'R1-1 probe: a run after tokens left the key token account mints nothing and changes no token'],
  ['Q-125-2', 'every key token account partly spent, one at 0: the run mints nothing'],
  ['Q-125-3', 'a mint with supply above 1,000,000,000 tokens gets no mint and keeps its supply'],
  ['Q-125-4', 'a mint with no supply yet gets exactly the whole supply in the key token account'],
  ['Q-125-5', 'a mint with part of its supply gets only the difference'],
  ['Q-125-6', 'the SOL needed stays the same after the key token accounts were partly spent'],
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
    ['test', '--', 'qa-tests/Qa125MintSupply.test.ts', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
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
