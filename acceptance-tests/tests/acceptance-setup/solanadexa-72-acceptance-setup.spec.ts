import { expect, test } from '@playwright/test'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, run, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-72: acceptance test setup for indexing (technical-standards.md 10;
// architecture.md 4.4, 7.8; SOLANADEXA-11 AC 12 (QA part)).
//
// The spec makes a clean clone of the commit under test, adds QA's own Kotlin test class to it, builds the service
// jar, and runs two things:
//   * QA's end-to-end test: the three fake providers on the ports of `application-acceptance.yaml` with the fixture
//     snapshot, and the service started as a separate process from its boot jar with the `acceptance` profile and a
//     throwaway PostgreSQL. It checks the REST API: the pools above the limit are indexed, the pool below it is not,
//     and a quote works (Q-072-1, Q-072-5).
//   * the smoke test the task asks for: `./gradlew :app:acceptanceSmokeTest` (Q-072-2).
// Two more checks read the clone: no product code changed for the indexer start (Q-072-3), and no secret or real
// provider URL is in the committed files (Q-072-4).

test.describe.configure({ mode: 'serial' })

const QA_CLASS = 'dexagg.app.qa072.Qa072AppTest'

interface CaseResult {
  status: 'passed' | 'failed' | 'skipped'
  detail: string
}

let checkout: CleanCheckout | undefined
let smokeOutput = ''
let smokeCode = -1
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

/** The files the task commit added or changed against the main branch of the clean clone. */
function changedFiles(dir: string): string[] {
  for (const ref of ['main', 'origin/main']) {
    const diff = run('git', ['diff', '--name-only', `${ref}...HEAD`], dir)
    if (diff.code === 0) return diff.output.split('\n').map((line) => line.trim()).filter(Boolean)
  }
  throw new Error('cannot compare the commit under test with main')
}

function expectResult(id: string): void {
  const result = results.get(id)
  expect(result, `no result for ${id}; smoke test output:\n${tail(smokeOutput)}`).toBeDefined()
  expect(result?.status, result?.detail).toBe('passed')
}

test.describe('acceptance test setup for indexing', () => {
  test.beforeAll(() => {
    test.setTimeout(60 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'app/src/test/kotlin/dexagg/app/qa072/Qa072AppTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa072AppTest.kt'), 'utf8'),
    )
    const jar = checkout.gradle(':app:bootJar', '-PskipWeb')
    if (jar.code !== 0) throw new Error(`bootJar failed:\n${tail(jar.output)}`)
    const qa = checkout.gradle(':app:test', '--tests', QA_CLASS, '-PskipWeb', '--continue')
    collect(join(checkout.dir, 'app', 'build', 'test-results', 'test'), QA_CLASS)
    const smoke = checkout.gradle(':app:acceptanceSmokeTest', '-PskipWeb')
    smokeCode = smoke.code
    smokeOutput = smoke.output
  })

  test.afterAll(() => checkout?.remove())

  test('Q-072-1 SOLANADEXA-11 AC 12 QA part: the fixture pools above the limit are indexed, the pool below is not', () => {
    expectResult('Q-072-1')
  })

  test('Q-072-2 the smoke test starts the fakes and the service through main, waits for query=USDC, and quotes a pair', () => {
    expect(smokeCode, `the smoke test failed:\n${tail(smokeOutput)}`).toBe(0)
    expect(smokeOutput, 'the smoke test did not pass').toContain('ACCEPTANCE SMOKE TEST PASSED')
    expect(smokeOutput, 'the smoke test did not quote a fixture pair').toMatch(/The quote SOL to USDC gives \d+ USDC units/)
    expect(smokeOutput, 'the smoke test did not report the first indexing time').toMatch(
      /The first indexing ended [\d.]+ s after the service answered/,
    )
  })

  test('Q-072-3 the indexer start did not change: startService and Indexer keep their product code', () => {
    const dir = checkout!.dir
    const changed = changedFiles(dir)
    const product = changed.filter(
      (file) => file.startsWith('app/src/main/kotlin/') || file.startsWith('solana-indexer/src/main/kotlin/'),
    )
    expect(product, 'a product Kotlin file changed').toEqual([])
    // No second way to start the indexer: the profile holds settings only, with no start hook.
    const profile = readFileSync(join(dir, 'app', 'src', 'main', 'resources', 'application-acceptance.yaml'), 'utf8')
    expect(profile).not.toMatch(/ApplicationRunner|CommandLineRunner|SmartLifecycle|ApplicationListener|@PostConstruct/)
  })

  test('Q-072-4 no secret and no real provider URL in the committed files', () => {
    const dir = checkout!.dir
    for (const file of changedFiles(dir)) {
      const text = readFileSync(join(dir, file), 'utf8')
      for (const raw of text.match(/\b(?:https?|wss?):\/\/[^\s"'`)]+/g) ?? []) {
        // The host part only: code may hold a template such as `http://127.0.0.1:$port$path`.
        const host = raw.match(/^(?:https?|wss?):\/\/([^:/?#]+)/)?.[1]
        expect(host, `${file}: an address that cannot be read ${raw}`).toBeDefined()
        expect(['127.0.0.1', 'localhost'], `${file}: a non-local provider address ${raw}`).toContain(host)
      }
      expect(text, `${file}: a secret-looking api key`).not.toMatch(/api[-_]?key\s*[:=]\s*["']?[A-Za-z0-9_-]{16,}/i)
      expect(text, `${file}: a bearer token`).not.toMatch(/Bearer\s+[A-Za-z0-9._-]{16,}/)
    }
  })

  test('Q-072-5 the indexed fixture pools give a quote for one fixture pair', () => {
    expectResult('Q-072-5')
  })
})
