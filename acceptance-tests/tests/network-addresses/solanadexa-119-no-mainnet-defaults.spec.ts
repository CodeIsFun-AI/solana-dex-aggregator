import { expect, test } from '@playwright/test'
import { spawnSync } from 'node:child_process'
import { cpSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-119: no mainnet default for the network or a program address in product code
// (architecture.md 13.2; SOLANADEXA-17 AC 1). The parts are a library with no HTTP API, so QA drives them through
// their public Kotlin API and QA's own source scan: this spec copies QA's Kotlin test class into a clean clone of the
// commit under test, runs it there with Gradle, and checks each scenario. For the two scan scenarios it adds a probe
// file to the clone (never to the repository) and runs the Developer's scan test, which must fail on the probe.
// The clone is thrown away. No product file of the repository is changed.

test.describe.configure({ mode: 'serial' })

const QA_CLASS = 'solana-dex/src/test/kotlin/dexagg/solana/dex/qa119/Qa119NoMainnetDefaultsTest.kt'
const QA_TEST = 'dexagg.solana.dex.qa119.Qa119NoMainnetDefaultsTest'
const SCAN_TEST = 'dexagg.solana.dex.keys.NetworkAddressesTest.no mainnet address is written outside the table'
const MAINNET_ADDRESS = '675kPX9MHTjS2zt1qfr1NYHuzeLXfQM9H24wFSUt1Mp8'

const SCENARIOS: Array<[string, string]> = [
  ['Q-119-1', 'F-17 AC 1 the five mainnet adapters use the 6_5 programs and the 7_5 vault authorities'],
  ['Q-119-2', 'F-17 AC 1 the five devnet adapters use the 13_2 devnet programs'],
  ['Q-119-3', 'tech no adapter is an object and each first constructor parameter is the network'],
  ['Q-119-4', 'tech no product function or constructor has a default network or program address'],
  ['Q-119-5', 'tech the scan leaves out only the table by its path and reports a copy named NetworkAddresses.kt'],
  ['Q-119-6', 'tech the scan fails when a product module folder is missing'],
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

function readResults(dir: string, className: string): Array<{ id: string; status: CaseResult['status']; detail: string }> {
  let files: string[] = []
  try {
    files = readdirSync(dir)
  } catch {
    return []
  }
  const file = files.find((name) => name.includes(className))
  if (!file) return []
  const reportXml = readFileSync(join(dir, file), 'utf8')
  const cases = reportXml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)
  const out: Array<{ id: string; status: CaseResult['status']; detail: string }> = []
  for (const match of cases) {
    const name = decode(match[1])
    const body = match[3] ?? ''
    const id = name.split(' ')[0]
    const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
    out.push({ id, status, detail: decode(body).slice(0, 4000) })
  }
  return out
}

function runGradle(cwd: string, ...args: string[]): { output: string; code: number } {
  const result = spawnSync('./gradlew', ['--console=plain', ...args], {
    cwd,
    encoding: 'utf8',
    maxBuffer: 512 * 1024 * 1024,
  })
  return { output: `${result.stdout}\n${result.stderr}`, code: result.status ?? -1 }
}

/** The test failed, and its failure message in the report names [expected]. */
function scanTestFailed(dir: string, expected: string): boolean {
  let xml = ''
  try {
    xml = readFileSync(join(dir, 'solana-dex', 'build', 'test-results', 'test', 'TEST-dexagg.solana.dex.keys.NetworkAddressesTest.xml'), 'utf8')
  } catch {
    return false
  }
  return xml.includes('<failure') && decode(xml).includes(expected)
}

test.beforeAll(() => {
  test.setTimeout(30 * 60 * 1000)
  checkout = new CleanCheckout()
  const dir = checkout.dir

  // Q-119-1 to Q-119-4: QA's own Kotlin test against the public API and QA's source scan.
  checkout.writeFile(QA_CLASS, readFileSync(join(__dirname, 'qa-tests', 'Qa119NoMainnetDefaultsTest.kt'), 'utf8'))
  const run = checkout.gradle(':solana-dex:test', '--tests', QA_TEST, '--continue')
  gradleOutput = run.output
  for (const result of readResults(join(dir, 'solana-dex', 'build', 'test-results', 'test'), QA_TEST)) {
    results.set(result.id, { status: result.status, detail: result.detail })
  }

  // Q-119-5: the scan passes on the real code, and reports a mainnet address in a copy of the table's file name
  // in another folder; the table itself is not reported. The probe file exists only in the thrown-away clone.
  const probe = 'app/src/main/kotlin/dexagg/app/probe/NetworkAddresses.kt'
  const plain = checkout.gradle(':solana-dex:test', '--tests', SCAN_TEST, '--rerun-tasks')
  mkdirSync(join(dir, 'app/src/main/kotlin/dexagg/app/probe'), { recursive: true })
  writeFileSync(join(dir, probe), `// QA probe for SOLANADEXA-119\nconst val PROBE = "${MAINNET_ADDRESS}"\n`)
  const withProbe = checkout.gradle(':solana-dex:test', '--tests', SCAN_TEST, '--rerun-tasks')
  rmSync(join(dir, probe), { force: true })
  if (plain.output.includes('BUILD SUCCESSFUL') && scanTestFailed(dir, probe)) {
    results.set('Q-119-5', { status: 'passed', detail: 'plain run passed; the probe run reported the copy' })
  } else {
    results.set('Q-119-5', {
      status: 'failed',
      detail: `plain run:\n${tail(plain.output)}\nprobe run:\n${tail(withProbe.output)}`,
    })
  }

  // Q-119-6: a copy of the clone with a product module folder missing must make the scan test fail.
  const copy = `${dir}-missing-module`
  cpSync(dir, copy, { recursive: true })
  // `jupiter` is not a dependency of solana-dex, so the scan test itself still compiles and runs.
  rmSync(join(copy, 'jupiter/src/main'), { recursive: true, force: true })
  const missing = runGradle(copy, ':solana-dex:test', '--tests', SCAN_TEST)
  if (scanTestFailed(copy, 'Missing product module folder')) {
    results.set('Q-119-6', { status: 'passed', detail: 'the scan failed on the missing jupiter/src/main folder' })
  } else {
    results.set('Q-119-6', { status: 'failed', detail: tail(missing.output) })
  }
  rmSync(copy, { recursive: true, force: true })
})

test.afterAll(() => checkout?.remove())

for (const [id, title] of SCENARIOS) {
  test(`${id} ${title}`, () => {
    const result = results.get(id)
    expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
    expect(result?.status, result?.detail).toBe('passed')
  })
}
