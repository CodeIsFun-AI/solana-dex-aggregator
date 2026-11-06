import { expect, test } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-40: the token picker in the web UI (architecture.md 9.2).
// No page renders the picker yet (the quote page is SOLANADEXA-44), so this spec copies QA's
// Vitest test (qa-tests/) into a clean clone of the commit under test, runs it there with the
// clone's own packages, and checks the result of each scenario. No product file of the clone is
// changed; the clone is thrown away (technical-standards.md 10).

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa040TokenPicker.test.tsx'
const QA_TARGET = 'web/src/qa-tests/Qa040TokenPicker.test.tsx'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-040-1', 'F-14 AC 1, F-12 AC 5: symbol search lists every token with full mint, in API order'],
  ['Q-040-2', 'F-14 AC 1: Enter searches without the Search button'],
  ['Q-040-3', 'F-14 AC 1: an address search gives exactly one token'],
  ['Q-040-4', 'F-12 AC 5: a second search replaces the list with the new answer'],
  ['Q-040-5', 'F-12 AC 7: a token with no symbol is shown by its mint only'],
  ['Q-040-6', 'F-12 AC 7: a picked token with no symbol shows its mint'],
  ['Q-040-7', 'technical: an empty result shows "No matching tokens."'],
  ['Q-040-8', 'technical: TOKEN_NOT_FOUND shows the API message'],
  ['Q-040-9', 'technical: clicking a result picks it and gives the token to the parent'],
  ['Q-040-10', 'architecture 8.2: the call is GET /api/v1/tokens?query= with the encoded text'],
  ['Q-040-11', 'F-12 AC 5: an older answer does not replace the latest search list'],
  ['Q-040-12', 'F-12 AC 5: an answer after a pick does not open the list again'],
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

  const web = join(checkout.dir, 'web')
  const install = run('npm', ['ci'], web)
  output += `npm ci:\n${install.output}\n`
  if (install.code !== 0) return

  const testRun = run(
    'npm',
    ['test', '--', 'src/qa-tests/Qa040TokenPicker.test.tsx', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
    web,
  )
  output += `npm test:\n${testRun.output}\n`
  if (testRun.code === 0 && !fileExists(join(web, RESULTS_FILE))) return

  let report: VitestJson
  try {
    report = JSON.parse(readFile(join(web, RESULTS_FILE))) as VitestJson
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

import { existsSync } from 'node:fs'

function fileExists(path: string): boolean {
  return existsSync(path)
}

function readFile(path: string): string {
  return readFileSync(path, 'utf8')
}
