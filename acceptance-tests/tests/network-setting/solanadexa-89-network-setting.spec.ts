import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-89: the setting `dexagg.network`, the devnet settings profile, and the wiring
// of the chosen network into the indexer and the balance reader (architecture.md 3.1, 3.2, 13.2, 13.5, 13.6;
// technical-standards.md 7, 9). The settings and the wiring have no HTTP API of their own, so QA keeps two Kotlin
// test classes: one starts the settings context (binding, checks, WARN, INFO line, the devnet example), and one starts
// the whole service with Testcontainers PostgreSQL and a fake RPC provider for each network. This spec copies them
// into a clean clone of the commit under test, runs them with Gradle, and checks each scenario. It also runs the two
// git check-ignore checks in the clone (scenario Q-089-12). No product file of the clone is changed.

test.describe.configure({ mode: 'serial' })

interface QaClass {
  source: string
  target: string
  className: string
}

const QA_CLASSES: QaClass[] = [
  {
    source: 'Qa089SettingsTest.kt',
    target: 'app/src/test/kotlin/dexagg/app/qa089/Qa089SettingsTest.kt',
    className: 'dexagg.app.qa089.Qa089SettingsTest',
  },
  {
    source: 'Qa089NetworkWiringTest.kt',
    target: 'app/src/test/kotlin/dexagg/app/qa089/Qa089NetworkWiringTest.kt',
    className: 'dexagg.app.qa089.Qa089NetworkWiringTest',
  },
]

const SCENARIOS: Array<[string, string]> = [
  ['Q-089-1', 'SOLANADEXA-17 AC 1 with no network setting the service uses the mainnet table'],
  ['Q-089-2', 'SOLANADEXA-17 AC 1 with devnet the service uses the devnet table'],
  ['Q-089-3', 'SOLANADEXA-17 AC 1 the network setting binds in any letter case'],
  ['Q-089-4', 'SOLANADEXA-17 AC 1 a restart with the other network uses the other table with no new build'],
  ['Q-089-5', 'architecture 3.2 a wrong network value stops the start and names dexagg network'],
  ['Q-089-6', 'architecture 3.2 an empty network value stops the start and names dexagg network'],
  ['Q-089-7', 'architecture 13.5 the no ws-url WARN is logged when the full read is longer than the freshness limit'],
  ['Q-089-8', 'architecture 13.5 no WARN when the full read is not longer than the freshness limit'],
  ['Q-089-9', 'technical-standards 7 the devnet example file holds no secret'],
  ['Q-089-10', 'technical-standards 7 a copy of the example loads as the profile devnet and binds its values'],
  ['Q-089-11', 'architecture 13.5 and 13.6 the example file holds the devnet values and the anchor mint comment'],
  ['Q-089-12', 'technical-standards 9 git ignores application-devnet.yml and keeps the example file'],
  ['Q-089-13', 'architecture 3.1 the start logs the chosen network at INFO'],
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

/** Q-089-12: the two git check-ignore checks of technical-standards.md 9, run in the clean clone. */
function checkGitIgnore(clone: CleanCheckout): CaseResult {
  const ignored = run('git', ['check-ignore', '-v', 'app/src/main/resources/application-devnet.yml'], clone.dir)
  const example = run('git', ['check-ignore', 'app/src/main/resources/application-devnet.example.yml'], clone.dir)
  const tracked = run('git', ['ls-files', 'app/src/main/resources/application-devnet.example.yml'], clone.dir)
  const detail =
    `check-ignore -v application-devnet.yml (rc ${ignored.code}):\n${ignored.output}\n` +
    `check-ignore application-devnet.example.yml (rc ${example.code}):\n${example.output}\n` +
    `ls-files application-devnet.example.yml (rc ${tracked.code}):\n${tracked.output}`
  // The exact path at the root .gitignore names the ignored file, and the example file has no rule and is tracked.
  const rule = /^\.gitignore:\d+:app\/src\/main\/resources\/application-devnet\.yml\tapp\/src\/main\/resources\/application-devnet\.yml$/m
  const ok =
    ignored.code === 0 &&
    rule.test(ignored.output) &&
    example.code === 1 &&
    example.output.trim() === '' &&
    tracked.code === 0 &&
    tracked.output.trim().endsWith('app/src/main/resources/application-devnet.example.yml')
  return { status: ok ? 'passed' : 'failed', detail }
}

test.describe('network setting and devnet settings profile', () => {
  test.beforeAll(() => {
    test.setTimeout(60 * 60 * 1000)
    checkout = new CleanCheckout()
    for (const qa of QA_CLASSES) {
      checkout.writeFile(qa.target, readFileSync(join(__dirname, 'qa-tests', qa.source), 'utf8'))
    }
    gradleOutput = checkout.gradle(
      ':app:test',
      ...QA_CLASSES.flatMap((qa) => ['--tests', qa.className]),
      '-PskipWeb',
      '--continue',
    ).output
    for (const qa of QA_CLASSES) {
      collect(join(checkout.dir, 'app', 'build', 'test-results', 'test'), qa.className)
    }
    results.set('Q-089-12', checkGitIgnore(checkout!))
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
