import { expect, test } from '@playwright/test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-87: the token picker shows its fixed text when a search
// fails with no 8.1 answer (architecture.md 9.2, SOLANADEXA-12 AC 10 and AC 11).
// No page renders the picker yet (the quote page is SOLANADEXA-44), so this spec copies QA's
// Vitest test (qa-tests/) into a clean clone of the commit under test, runs it there with the
// clone's own packages, and checks the result of each scenario. No product file of the clone is
// changed; the clone is thrown away (technical-standards.md 10).

test.describe.configure({ mode: 'serial' })

const QA_FILE = 'Qa087TokenPickerFailureText.test.tsx'
const QA_TARGET = 'web/src/qa-tests/Qa087TokenPickerFailureText.test.tsx'
const RESULTS_FILE = 'qa-results.json'

const SCENARIOS: Array<[string, string]> = [
  ['Q-087-1', 'F-12 AC 10: a network failure shows only "Tokens could not be loaded."'],
  ['Q-087-2', 'F-12 AC 10: a 502 HTML page shows only the fixed text'],
  ['Q-087-3', 'F-12 AC 10: a 5xx answer with an empty body shows only the fixed text'],
  ['Q-087-4', 'F-12 AC 10: an error status with JSON that is not 8.1 shows only the fixed text'],
  ['Q-087-5', 'F-12 AC 10: a 200 HTML page shows only the fixed text'],
  ['Q-087-6', 'F-12 AC 10: a 200 JSON body with no "tokens" list shows only the fixed text'],
  ['Q-087-7', 'F-12 AC 10: a 200 body with a token of the wrong form shows only the fixed text'],
  ['Q-087-8', 'F-12 AC 10 / 9.2: a 200 body in the 8.1 error form shows only the fixed text'],
  ['Q-087-9', 'F-12 AC 10: a failed search removes a list that was shown and shows only the fixed text'],
  ['Q-087-10', 'F-12 AC 10: a token picked earlier stays picked and shown after a failed search'],
  ['Q-087-11', 'F-12 AC 10: a later result list replaces the fixed text'],
  ['Q-087-12', 'F-12 AC 10: a later empty result replaces the fixed text with "No matching tokens."'],
  ['Q-087-13', 'F-12 AC 10: a later TOKEN_NOT_FOUND answer replaces the fixed text with its message'],
  ['Q-087-14', 'technical: a failure of an older search shows no text and changes nothing'],
  ['Q-087-15', 'technical: a failure that arrives after a pick shows no text and changes nothing'],
  ['Q-087-16', 'technical: a 500 INTERNAL_ERROR body shows its own message, not the fixed text'],
  ['Q-087-17', 'F-12 AC 11: an empty text is searched and shows "No matching tokens."'],
  ['Q-087-18', 'F-12 AC 11: a text of only spaces is searched and shows "No matching tokens."'],
  ['Q-087-19', 'F-12 AC 10: a failed search clears a TOKEN_NOT_FOUND message and shows only the fixed text'],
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
    ['test', '--', 'src/qa-tests/Qa087TokenPickerFailureText.test.tsx', '--reporter=json', `--outputFile=${RESULTS_FILE}`],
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
