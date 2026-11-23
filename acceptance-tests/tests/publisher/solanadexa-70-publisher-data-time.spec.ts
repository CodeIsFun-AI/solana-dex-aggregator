import { expect, test } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { readdirSync, readFileSync } from 'node:fs'
import { join } from 'node:path'
import { CleanCheckout, tail } from '../gradle-build/gradle-build'

// QA acceptance tests for SOLANADEXA-70: the publisher publishes a market snapshot every publish-interval, with each
// indexed pool's data time by architecture.md 5.4 (ADR-012). The publisher has no HTTP API of its own (the app wires
// it in SOLANADEXA-71), so QA copies its Kotlin test class (qa-tests/) into a clean clone of the commit under test and
// runs it there with Gradle: the publisher is used through its own contract, the core market store and quote service
// read the published snapshot, and the clock is moved by hand. The last test checks the technical criterion that the
// branch changes nothing in `core`.

test.describe.configure({ mode: 'serial' })

const CLASS_NAME = 'dexagg.solana.indexer.qa070.Qa070PublisherTest'
const SCENARIOS: Array<[string, string]> = [
  ['Q-070-1', 'SOLANADEXA-11 AC 8 a quiet pool with a live session keeps an age under 2 s for 5 minutes'],
  ['Q-070-2', 'SOLANADEXA-11 AC 10 with no live session the age grows and the quote says DataTooOld'],
  ['Q-070-3', 'SOLANADEXA-11 AC 5 and SOLANADEXA-13 AC 5 a waiting change keeps the data time and the build moves it'],
  ['Q-070-4', 'the 5-4 example a new session live after the read does not move the data time'],
  ['Q-070-5', 'publishing 10,000 pools takes less than 100 ms'],
  ['Q-070-6', 'a failed pool is not published and a pool with no data is a saved pool'],
  [
    'Q-070-8',
    'the snapshot holds only the indexed pools and their tokens and a built pool quote passes to it',
  ],
  ['Q-070-9', 'the publisher started early publishes nothing until it is told and stops on stop'],
  ['Q-070-10', 'a new snapshot is published every publish interval'],
  ['Q-070-11', 'SOLANADEXA-11 AC 8 a session live since the read time counts and one live after it does not'],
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

test.describe('publisher data time and market snapshots', () => {
  test.beforeAll(() => {
    test.setTimeout(20 * 60 * 1000)
    checkout = new CleanCheckout()
    checkout.writeFile(
      'solana-indexer/src/test/kotlin/dexagg/solana/indexer/qa070/Qa070PublisherTest.kt',
      readFileSync(join(__dirname, 'qa-tests', 'Qa070PublisherTest.kt'), 'utf8'),
    )
    const run = checkout.gradle(':solana-indexer:test', '--tests', CLASS_NAME, '--continue')
    gradleOutput = run.output
    const dir = join(checkout.dir, 'solana-indexer', 'build', 'test-results', 'test')
    let files: string[] = []
    try {
      files = readdirSync(dir)
    } catch {
      return
    }
    const file = files.find((name) => name.includes('Qa070PublisherTest'))
    if (!file) return
    const xml = readFileSync(join(dir, file), 'utf8')
    for (const match of xml.matchAll(/<testcase name="([^"]*)"[^>]*?(\/>|>([\s\S]*?)<\/testcase>)/g)) {
      const name = decode(match[1])
      const body = match[3] ?? ''
      const status = body.includes('<failure') || body.includes('<error') ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed'
      results.set(name.split(' ')[0], { status, detail: decode(body).slice(0, 4000) })
    }
  })

  test.afterAll(() => checkout?.remove())

  for (const [id, title] of SCENARIOS) {
    test(`${id} ${title}`, () => {
      const result = results.get(id)
      expect(result, `no result for ${id}; Gradle output:\n${tail(gradleOutput)}`).toBeDefined()
      expect(result?.status, result?.detail).toBe('passed')
    })
  }

  // Q-070-7: technical criterion — the branch changes nothing in `core`.
  test('Q-070-7 the branch changes nothing in core', () => {
    const root = join(__dirname, '..', '..', '..')
    const base = execFileSync('git', ['merge-base', 'main', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim()
    const changed = execFileSync('git', ['diff', '--name-only', `${base}..HEAD`], { cwd: root, encoding: 'utf8' })
      .split('\n')
      .filter((line) => line.length > 0)
    const coreChanges = changed.filter((file) => file.startsWith('core/'))
    expect(coreChanges, `core changed: ${coreChanges.join(', ')}`).toEqual([])
  })
})
