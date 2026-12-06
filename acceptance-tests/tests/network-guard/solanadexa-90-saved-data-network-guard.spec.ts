import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-90: the saved-data network guard at start (architecture.md 13.6, 7.10, 3.2;
// SOLANADEXA-17 AC 2 and AC 4; PD-10). The guard has no HTTP API, so QA keeps one Kotlin test class that starts the
// whole service as the owner does, against a throwaway PostgreSQL (Testcontainers) and a fake RPC server, and one
// scenario that starts the built service jar with `java -jar`. This spec copies the class into a clean clone of the
// commit under test, builds the service jar, runs the class with Gradle, and checks each scenario's result. It adds
// only the QA test file to the clone, and the clone is thrown away.

test.describe.configure({ mode: 'serial' })

const QA = {
  source: 'Qa090SavedDataNetworkGuardTest.kt',
  target: 'app/src/test/kotlin/dexagg/app/qa090/Qa090SavedDataNetworkGuardTest.kt',
  className: 'dexagg.app.qa090.Qa090SavedDataNetworkGuardTest',
}

const SCENARIOS: Array<[string, string]> = [
  ['Q-090-1', 'SOLANADEXA-17 AC 2 no network key with step 1 data and a mainnet start is a normal restart'],
  ['Q-090-2', 'SOLANADEXA-17 AC 4 no network key with step 1 data and a devnet start stops and changes no table'],
  ['Q-090-3', 'SOLANADEXA-17 AC 4 mainnet saved data and a devnet start stops with the plain message'],
  ['Q-090-4', 'SOLANADEXA-17 AC 4 devnet saved data and a mainnet start stops with the plain message'],
  ['Q-090-5', 'architecture 13.6 the same value lets the start go on'],
  ['Q-090-6', 'architecture 13.6 no key and no saved data writes the chosen devnet network'],
  ['Q-090-7', 'architecture 13.6 no key and no saved data writes the chosen mainnet network'],
  ['Q-090-8', 'architecture 7.10 and 13.6 a token row alone is saved data'],
  ['Q-090-9', 'architecture 7.10 and 13.6 a state key alone is saved data'],
  ['Q-090-10', 'SOLANADEXA-17 AC 4 the whole service stops with code 1 and a plain message'],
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

/** Reads the JUnit XML of one class from a `test-results` folder into [results]. */
function collect(resultsDir: string, className: string): void {
  let files: string[] = []
  try {
    files = readdirSync(resultsDir)
  } catch {
    return
  }
  const file = files.find((name) => name.includes(className))
  if (!file) return
  const xml = readFileSync(join(resultsDir, file), 'utf8')
  for (const match of xml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    results.set(name.split(' ')[0], { status, detail: decode(body).slice(0, 4000) })
  }
}

test.describe('saved-data network guard at start', () => {
  test.beforeAll(() => {
    test.setTimeout(60 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(QA.target, readFileSync(join(__dirname, 'qa-tests', QA.source), 'utf8'))

    // Q-090-10 starts the boot jar from the outside; build it in the clone first. Then run the QA class.
    const jarBuild = checkout.gradle(':app:bootJar', '-PskipWeb')
    if (jarBuild.code !== 0) {
      throw new Error(`bootJar failed:\n${tail(jarBuild.output, 80)}`)
    }
    gradleOutput = checkout.gradle(
      ':app:test',
      '--tests',
      QA.className,
      '-PskipWeb',
      '--continue',
    ).output
    collect(join(checkout.dir, 'app', 'build', 'test-results', 'test'), QA.className)
  })

  test.afterAll(() => checkout?.remove())

  for (const [id, title] of SCENARIOS) {
    test(`${id} ${title}`, () => {
      const result = results.get(id)
      expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
      expect(result?.status, result?.detail).toBe('passed')
    })
  }
})
